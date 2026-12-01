package com.ctg.innovic.cmmpdi.dirsync.service.impl;

import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapGroup;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPExchangeLdapUser;
import com.ctg.innovic.cmmpdi.dirsync.utils.Constants;
import com.ctg.innovic.cmmpdi.dirsync.utils.LdifUtils;
import com.ctg.innovic.cmmpdi.dirsync.utils.LogUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.NotNull;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.ldap.NameAlreadyBoundException;
import org.springframework.ldap.NameNotFoundException;
import org.springframework.ldap.UncategorizedLdapException;
import org.springframework.ldap.core.ContextMapper;
import org.springframework.ldap.core.DirContextAdapter;
import org.springframework.ldap.core.DirContextOperations;
import org.springframework.ldap.core.LdapTemplate;
import org.springframework.ldap.query.LdapQuery;
import org.springframework.ldap.query.LdapQueryBuilder;
import org.springframework.ldap.support.LdapNameBuilder;
import org.springframework.stereotype.Service;

import javax.mail.internet.AddressException;
import javax.mail.internet.InternetAddress;
import javax.naming.InvalidNameException;
import javax.naming.Name;
import javax.naming.NamingException;
import javax.naming.directory.Attribute;
import javax.naming.directory.Attributes;
import javax.naming.directory.BasicAttribute;
import javax.naming.directory.DirContext;
import javax.naming.directory.ModificationItem;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class CMMPDILdapUserService {

    private static final Logger logger = LogManager.getLogger(CMMPDILdapUserService.class);
    private static final DateTimeFormatter LDAP_TIMESTAMP_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss.S'Z'").withZone(ZoneOffset.UTC);

    private static final Set<String> SKIP_ON_UPDATE = Set.of(
            Constants.LdapField.OBJECT_CLASS.toLowerCase(Locale.ROOT),
            Constants.LdapField.WHEN_CREATED.toLowerCase(Locale.ROOT),
            Constants.LdapField.CN.toLowerCase(Locale.ROOT)
    );

    private final boolean executionDryrun;
    private final CMMPDILdapCacheService cmmpdiLdapCacheService;
    private final LdapTemplate ldapTemplate;
    private final CMMPDILdapQueryService cmmpdiLdapQueryService;

    public CMMPDILdapUserService(
            @Value("${execution.dryrun:false}") boolean executionDryrun,
            @Qualifier("cmmpdiLdapTemplate") LdapTemplate ldapTemplate,
            CMMPDILdapCacheService cacheService,
            CMMPDILdapQueryService cmmpdiLdapQueryService) {
        this.executionDryrun = executionDryrun;
        this.ldapTemplate = ldapTemplate;
        this.cmmpdiLdapCacheService = cacheService;
        this.cmmpdiLdapQueryService = cmmpdiLdapQueryService;
    }

    // -------------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------------

    public List<CMMPDILdapUser> getAllUserUnderParamOU(@NotNull String pOU) {
        logEntering();

        logger.info("Trying to fetch CMMP-DI directory users under OU {}", pOU);

        LdapQuery query = LdapQueryBuilder.query()
                .base(pOU)
                .where(Constants.LdapField.OBJECT_CLASS).is("inetOrgPerson");

        logger.debug("LDAP Base DN: {}, filter: {}", query.base(), query.filter());

        List<CMMPDILdapUser> result = ldapTemplate.find(query, CMMPDILdapUser.class);
        logger.info("{} users have been fetched from directory", String.format("%06d", result.size()));

        return result;
    }

    public boolean createOrUpdateCMMPDIUser(@NotNull CMMPExchangeLdapUser exchangeUser) throws NamingException {
        logEntering();

        String smtp = normalizeEmail(exchangeUser.getMail());
        if (smtp.isEmpty()) {
            logger.warn("Skipping user with blank SMTP address, original DN = {}", exchangeUser.getDn());
            return false;
        }

        CMMPDILdapUser existingUser = this.cmmpdiLdapCacheService.getCMMPDIUserDnBySMTP(smtp);
        if (existingUser != null) {
            return updateCMMPDIUser(exchangeUser, existingUser);
        }

        // Remove colliding group if the SMTP address was previously assigned to a group
        CMMPDILdapGroup existingGroup = cmmpdiLdapCacheService.getCMMPDIGroupDnBySMTP(smtp);
        if (existingGroup != null) {
            logger.info("Detected SMTP address {} already used by group {}, removing group object.",
                    smtp, existingGroup.getDn());

            if (!executionDryrun) {
                if (!cmmpdiLdapQueryService.deleteCMMPDIBDOObjectByGroup(existingGroup)) {
                    logger.error("Failed to remove colliding group {} for SMTP {}; aborting user creation.",
                            existingGroup.getDn(), smtp);
                    return false;
                }
                cmmpdiLdapCacheService.removeGroupCache(existingGroup);
            }
        }

        logger.info("Going to create user object with SMTP address = {}, original DN = {}",
                smtp, exchangeUser.getDn());
        return createCMMPDIUser(transformToCMMPDIUser(exchangeUser, null));
    }

    public boolean deleteCMMPDIUserByDN(@NotNull CMMPDILdapUser cmmpdiUser) {
        logEntering();

        if (StringUtils.isBlank(cmmpdiUser.getDn())) {
            logger.warn("Cannot delete user with blank DN (email={})", cmmpdiUser.getEmail());
            return false;
        }

        Name dn = LdapNameBuilder.newInstance(cmmpdiUser.getDn()).build();
        logger.info("Going to delete user object with DN '{}' from WGD", dn);

        if (executionDryrun) {
            return true;
        }

        try {
            ldapTemplate.unbind(dn);
            return true;
        } catch (NameNotFoundException e) {
            logger.warn("User DN '{}' already absent during delete", dn);
            return true;
        } catch (Exception e) {
            logger.error("Failed to delete user DN '{}': {}", dn, e.getMessage(), e);
            return false;
        }
    }

    // -------------------------------------------------------------------------
    // Creation & Update Workflows
    // -------------------------------------------------------------------------

    protected boolean createCMMPDIUser(CMMPExchangeLdapUser exchangeUser) throws NamingException {
        return createCMMPDIUser(transformToCMMPDIUser(exchangeUser, null));
    }

    protected boolean createCMMPDIUser(CMMPDILdapUser user) throws NamingException {
        String cn = getLocalPart(user.getEmail());
        if (cn == null) {
            logger.error("Cannot create BDO user: invalid or missing email '{}'", user.getEmail());
            return false;
        }

        LdapNameBuilder builder = LdapNameBuilder.newInstance(Constants.LdapOu.BDO);
        String[] ous = extractOus(user.getDn());
        logger.debug("OU array = {}", Arrays.toString(ous));

        for (int i = ous.length - 2; i >= 0; i--) {
            builder.add("ou", ous[i]);
        }
        Name dn = builder.add("cn", cn).build();

        DirContextAdapter context = buildBaseUserContext(dn, cn, user);
        setAttributeIfNotBlank(context, Constants.LdapField.DISTINGUISHED_NAME, user.getDistinguishedName());
        setAttributeIfNotBlank(context, Constants.LdapField.EXTENSION_ATTRIBUTE_7, user.getExtensionAttribute7());
        context.setAttributeValue(Constants.LdapField.WHEN_CREATED, formatTimestampOrNow(user.getWhenCreatedInstant()));
        context.setAttributeValue(Constants.LdapField.WHEN_CHANGED, formatTimestampOrNow(user.getWhenChangedInstant()));

        return bindAndCacheUser(context, user.getEmail(), false);
    }

    protected boolean createWGDCMMPDIUser(@NotNull CMMPDILdapUser user) throws NamingException {
        String localPart = getLocalPart(user.getEmail());
        if (localPart == null) {
            logger.error("Cannot create WGD user: invalid or missing email '{}'", user.getEmail());
            return false;
        }

        String cn = "wgd_" + localPart;
        Name dn = LdapNameBuilder.newInstance()
                .add("OU", "CMMPDI-BDOs")
                .add("OU", "WGD")
                .add("OU", "User")
                .add("cn", cn)
                .build();

        DirContextAdapter context = buildBaseUserContext(dn, cn, user);

        // WGD users are created as disabled accounts
        context.setAttributeValue(Constants.LdapField.USER_ACCOUNT_CONTROL, "514");
        context.setAttributeValue(Constants.LdapField.ACCT_STATUS, "D");

        context.setAttributeValues(Constants.LdapField.OU_PATH, new String[]{
                "/",
                "/CMMPDI-BDOs",
                "/CMMPDI-BDOs/WGD",
                "/CMMPDI-BDOs/WGD/User"
        });

        context.setAttributeValue(Constants.LdapField.WHEN_CREATED, formatTimestampOrNow(user.getWhenCreatedInstant()));
        context.setAttributeValue(Constants.LdapField.WHEN_CHANGED, formatTimestampOrNow(user.getWhenChangedInstant()));
        context.setAttributeValue(Constants.LdapField.DISTINGUISHED_NAME, dn.toString());

        dumpLdifIfDebug("debug/" + cn + ".ldif", context);
        return bindAndCacheUser(context, user.getEmail(), true);
    }

    protected boolean updateCMMPDIUser(CMMPExchangeLdapUser exchangeUser) {
        String smtp = normalizeEmail(exchangeUser.getMail());
        if (smtp.isEmpty()) {
            return false;
        }
        CMMPDILdapUser existingUser = cmmpdiLdapCacheService.getCMMPDIUserDnBySMTP(smtp);
        return updateCMMPDIUser(exchangeUser, existingUser);
    }

    private boolean updateCMMPDIUser(CMMPExchangeLdapUser exchangeUser, CMMPDILdapUser cmmpdiUser) {
        if (cmmpdiUser == null) {
            return false;
        }
        int extAttr3 = parseIntOrDefault(cmmpdiUser.getExtensionAttribute3(), -1);
        // Only update eligible non-mailbox entries (extensionAttribute3 between 0 and 3)
        if (extAttr3 >= 0 && extAttr3 <= 3) {
            updateUserAttributes(exchangeUser, cmmpdiUser);
        }
        return true;
    }

    private void updateUserAttributes(CMMPExchangeLdapUser exchangeUser, CMMPDILdapUser cmmpdiUser) {
        logEntering();

        Name dn = LdapNameBuilder.newInstance(cmmpdiUser.getDn()).build();
        logger.debug("Going to update user attributes for smtp='{}', DN='{}'...", cmmpdiUser.getEmail(), dn);

        List<ModificationItem> mods = new ArrayList<>();

        addDiffIfChanged(mods, Constants.LdapField.DISPLAY_NAME,
                toCleanString(exchangeUser.getDisplayName()),
                toCleanString(cmmpdiUser.getDisplayName()));

        addDiffIfChanged(mods, Constants.LdapField.TITLE,
                toCleanString(exchangeUser.getTitle()),
                toCleanString(cmmpdiUser.getTitle()));

        addDiffIfChanged(mods, Constants.LdapField.SN,
                toCleanString(exchangeUser.getSn()),
                toCleanString(cmmpdiUser.getSurname()));

        addDiffIfChanged(mods, Constants.LdapField.GIVEN_NAME,
                toCleanString(exchangeUser.getGivenName()),
                toCleanString(cmmpdiUser.getFirstName()));

        addDiffIfChanged(mods, Constants.LdapField.TELEPHONE_NUMBER,
                toCleanString(exchangeUser.getTelephoneNumber()),
                toCleanString(cmmpdiUser.getTelephoneNumber()));

        addDiffIfChanged(mods, Constants.LdapField.PHYSICAL_DELIVERY_OFFICE_NAME,
                toCleanString(exchangeUser.getPhysicalDeliveryOfficeName()),
                toCleanString(cmmpdiUser.getPhysicalDeliveryOfficeName()));

        addDiffIfChanged(mods, Constants.LdapField.PROXY_ADDRESSES,
                normalizeProxyAddresses(exchangeUser.getProxyAddresses()),
                normalizeProxyAddressesString(cmmpdiUser.getProxyAddresses()));

        addDiffIfChanged(mods, Constants.LdapField.EXTENSION_ATTRIBUTE_1,
                toCleanString(exchangeUser.getExtensionAttribute1()),
                toCleanString(cmmpdiUser.getExtensionAttribute1()));

        addDiffIfChanged(mods, Constants.LdapField.EXTENSION_ATTRIBUTE_3,
                toCleanString(exchangeUser.getExtensionAttribute3()),
                toCleanString(cmmpdiUser.getExtensionAttribute3()));

        addDiffIfChanged(mods, Constants.LdapField.EXTENSION_ATTRIBUTE_7,
                toCleanString(exchangeUser.getExtensionAttribute7()),
                toCleanString(cmmpdiUser.getExtensionAttribute7()));

        addDiffIfChanged(mods, Constants.LdapField.HIDE_FROM_ADDRESS_LISTS,
                toCleanString(exchangeUser.getMsExchHideFromAddressLists()),
                toCleanString(cmmpdiUser.getHideFromAddressLists()));

        String srcCertBase64 = StringUtils.trimToEmpty(toBase64Cert(exchangeUser.getUserCertificate()));
        addDiffIfChanged(mods, Constants.LdapField.USER_CERT,
                srcCertBase64,
                normalizeStoredCertToBase64(cmmpdiUser.getUserCert()));

        addDiffIfChanged(mods, Constants.LdapField.G_CERT,
                srcCertBase64,
                normalizeStoredCertToBase64(cmmpdiUser.getgCert()));

        if (mods.isEmpty()) {
            logger.info("No difference is detected for user object '{}'", exchangeUser.getMail());
            return;
        }

        mods.add(new ModificationItem(DirContext.REPLACE_ATTRIBUTE,
                new BasicAttribute(Constants.LdapField.WHEN_CHANGED, LDAP_TIMESTAMP_FORMAT.format(Instant.now()))));

        mods.forEach(mod -> logger.info("{} {}", dn, mod));

        if (!executionDryrun) {
            ldapTemplate.modifyAttributes(dn, mods.toArray(new ModificationItem[0]));
            String normalizedEmail = normalizeEmail(cmmpdiUser.getEmail());
            if (!normalizedEmail.isEmpty()) {
                cmmpdiLdapCacheService.addUserCache(normalizedEmail);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Shared Helpers
    // -------------------------------------------------------------------------

    private CMMPDILdapUser transformToCMMPDIUser(CMMPExchangeLdapUser src, CMMPDILdapUser existing)
            throws InvalidNameException {
        logEntering();

        // Never mutate an object retrieved from cache; instantiate a new DTO if existing is null
        CMMPDILdapUser target = (existing != null) ? existing : new CMMPDILdapUser();

        if (StringUtils.isNotBlank(src.getDn())) {
            target.setDn(new LdapName(src.getDn()));
        }
        target.setDisplayName(src.getDisplayName());
        target.setSurname(src.getSn());
        target.setFirstName(src.getGivenName());
        target.setCommonName(src.getCn());
        target.setDistinguishedName(src.getDistinguishedName());
        target.setEmail(normalizeEmail(src.getMail()));
        target.setTelephoneNumber(src.getTelephoneNumber());
        target.setPhysicalDeliveryOfficeName(src.getPhysicalDeliveryOfficeName());
        target.setTitle(src.getTitle());
        target.setHideFromAddressLists(src.getMsExchHideFromAddressLists());

        Instant now = Instant.now();
        target.setWhenChanged(now);
        if (existing == null || target.getWhenCreatedInstant() == null) {
            target.setWhenCreated(now);
        }

        String normalizedProxies = normalizeProxyAddresses(src.getProxyAddresses());
        if (!normalizedProxies.isEmpty()) {
            target.setProxyAddresses(normalizedProxies);
        }

        if (src.getUserCertificate() != null && src.getUserCertificate().length > 0) {
            target.setUserCert(src.getUserCertificate());
            target.setgCert(src.getUserCertificate());
        }

        target.setExtensionAttribute1(toNullableString(src.getExtensionAttribute1()));
        target.setExtensionAttribute3(toNullableString(src.getExtensionAttribute3()));
        target.setExtensionAttribute7(toNullableString(src.getExtensionAttribute7()));

        return target;
    }

    private DirContextAdapter buildBaseUserContext(Name dn, String cn, @NotNull CMMPDILdapUser user) {
        logger.debug("Generate DN = {}", dn);

        DirContextAdapter context = new DirContextAdapter(dn);
        context.setUpdateMode(false);
        context.setAttributeValues(Constants.LdapField.OBJECT_CLASS, new String[]{
                "top", "person", "organizationalPerson", "inetOrgPerson", "user"
        });

        context.setAttributeValue(Constants.LdapField.CN, cn);
        setAttributeIfNotBlank(context, Constants.LdapField.SN, user.getSurname());
        setAttributeIfNotBlank(context, Constants.LdapField.GIVEN_NAME, user.getFirstName());
        setAttributeIfNotBlank(context, Constants.LdapField.DISPLAY_NAME, user.getDisplayName());
        setAttributeIfNotBlank(context, Constants.LdapField.MAIL, user.getEmail());
        setAttributeIfNotBlank(context, Constants.LdapField.TELEPHONE_NUMBER, user.getTelephoneNumber());
        setAttributeIfNotBlank(context, Constants.LdapField.TITLE, user.getTitle());
        setAttributeIfNotBlank(context, Constants.LdapField.PHYSICAL_DELIVERY_OFFICE_NAME, user.getPhysicalDeliveryOfficeName());
        setAttributeIfNotBlank(context, Constants.LdapField.EXTENSION_ATTRIBUTE_1, user.getExtensionAttribute1());
        setAttributeIfNotBlank(context, Constants.LdapField.EXTENSION_ATTRIBUTE_3, user.getExtensionAttribute3());
        setAttributeIfNotBlank(context, Constants.LdapField.PROXY_ADDRESSES, user.getProxyAddresses());

        if (user.getHideFromAddressLists() != null) {
            setAttributeIfNotBlank(context, Constants.LdapField.HIDE_FROM_ADDRESS_LISTS,
                    toCleanString(user.getHideFromAddressLists()));
        }

        context.setAttributeValue(Constants.LdapField.USER_ACCOUNT_CONTROL, "514");

        setCertAttributeIfPresent(context, Constants.LdapField.USER_CERT_17, user.getUserCert17());
        setCertAttributeIfPresent(context, Constants.LdapField.USER_CERT_18, user.getUserCert18());
        setCertAttributeIfPresent(context, Constants.LdapField.USER_CERT, user.getUserCert());
        setCertAttributeIfPresent(context, Constants.LdapField.G_CERT, user.getgCert());

        return context;
    }

    public static String toBase64Cert(byte[] derBytes) {
        if (derBytes == null || derBytes.length == 0) {
            return null;
        }
        return Base64.getEncoder().encodeToString(derBytes);
    }

    private boolean bindAndCacheUser(DirContextAdapter context, String email, boolean skipIfExists)
            throws NamingException {
        logger.debug("Binding LDAP user context: {}", context);
        if (executionDryrun) {
            return true;
        }

        String normalizedEmail = normalizeEmail(email);

        try {
            ldapTemplate.bind(context);
            if (!normalizedEmail.isEmpty()) {
                cmmpdiLdapCacheService.addUserCache(normalizedEmail);
            }
            return true;
        } catch (NameAlreadyBoundException e) {
            return handleExistingEntryOnBind(context, normalizedEmail, skipIfExists);
        } catch (UncategorizedLdapException e) {
            if (isAlreadyExistsError(e)) {
                return handleExistingEntryOnBind(context, normalizedEmail, skipIfExists);
            }
            logger.error("Failed to bind user {} (UncategorizedLdapException): {}",
                    context.getDn(), e.getMessage(), e);
            return false;
        } catch (Exception e) {
            logger.error("Failed to bind user {}: {}", context.getDn(), e.getMessage(), e);
            return false;
        }
    }

    private boolean handleExistingEntryOnBind(DirContextAdapter context, String normalizedEmail, boolean skipIfExists) {
        if (skipIfExists) {
            logger.info("User {} already exists; skipping update as requested.", context.getDn());
            if (!normalizedEmail.isEmpty()) {
                cmmpdiLdapCacheService.addUserCache(normalizedEmail);
            }
            return true;
        }

        try {
            DirContextOperations existing = findExistingEntry(context);
            if (existing == null) {
                logger.error("Server reported entry already exists for DN '{}', but lookup returned no match.",
                        context.getDn());
                return false;
            }

            Attributes attrs = context.getAttributes();
            for (Attribute attr : Collections.list(attrs.getAll())) {
                String name = attr.getID();
                if (SKIP_ON_UPDATE.contains(name.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                List<?> values = Collections.list(attr.getAll());
                existing.setAttributeValues(name, values.isEmpty() ? null : values.toArray());
            }

            logger.debug("Updating existing LDAP user context at DN '{}'", existing.getDn());
            ldapTemplate.modifyAttributes(existing);

            if (!normalizedEmail.isEmpty()) {
                cmmpdiLdapCacheService.addUserCache(normalizedEmail);
            }
            return true;
        } catch (Exception e) {
            logger.error("Failed to update existing user {}: {}", context.getDn(), e.getMessage(), e);
            return false;
        }
    }

    private DirContextOperations findExistingEntry(DirContextAdapter context) {
        try {
            return ldapTemplate.lookupContext(context.getDn());
        } catch (NameNotFoundException notFoundAtTargetDn) {
            // Handle cross-OU collision where server enforces global uniqueness on CN
            String cn = context.getStringAttribute(Constants.LdapField.CN);
            if (StringUtils.isBlank(cn)) {
                return null;
            }
            LdapQuery query = LdapQueryBuilder.query()
                    .where(Constants.LdapField.CN).is(cn);
            List<DirContextOperations> matches = ldapTemplate.search(
                    query,
                    (ContextMapper<DirContextOperations>) ctx -> (DirContextOperations) ctx
            );
            if (matches.isEmpty()) {
                return null;
            }
            Name existingDn = matches.get(0).getDn();
            logger.warn("User cn='{}' already exists under different DN '{}' (target was '{}'); updating in place.",
                    cn, existingDn, context.getDn());
            return ldapTemplate.lookupContext(existingDn);
        }
    }

    private boolean isAlreadyExistsError(org.springframework.ldap.NamingException ex) {
        Throwable cause = ex.getMostSpecificCause();
        String msg = (cause != null && cause.getMessage() != null)
                ? cause.getMessage()
                : ex.getMessage();
        return msg != null && (
                msg.contains("LdapEntryAlreadyExistsException")
                        || msg.contains("already exists")
                        || msg.contains("error code 68")
        );
    }

    private void addDiffIfChanged(List<ModificationItem> mods, String fieldName, String srcVal, String dstVal) {
        if (dstVal.equals(srcVal)) {
            return;
        }
        logger.debug("Detected {} difference, CMMP='{}', while CMMP-DI='{}'", fieldName, srcVal, dstVal);
        // Empty string is invalid for many LDAP syntaxes; pass a valueless BasicAttribute to clear it
        BasicAttribute attribute = srcVal.isEmpty()
                ? new BasicAttribute(fieldName)
                : new BasicAttribute(fieldName, srcVal);
        mods.add(new ModificationItem(DirContext.REPLACE_ATTRIBUTE, attribute));
    }

    private void setAttributeIfNotBlank(DirContextAdapter context, String fieldName, String value) {
        String trimmed = StringUtils.trimToNull(value);
        if (trimmed != null) {
            context.setAttributeValue(fieldName, trimmed);
        }
    }

    private void setCertAttributeIfPresent(DirContextAdapter context, String fieldName, byte[] certBytes) {
        if (certBytes != null && certBytes.length > 0) {
            context.setAttributeValue(fieldName, normalizeStoredCertToBase64(certBytes));
        }
    }

    /**
     * Prevents double-Base64 encoding when CMMPDILdapUser holds UTF-8 bytes of a
     * Base64-encoded string read back from LDAP instead of raw DER bytes.
     */
    private String normalizeStoredCertToBase64(byte[] certBytes) {
        if (certBytes == null || certBytes.length == 0) {
            return "";
        }
        if (isValidBase64Ascii(certBytes)) {
            return new String(certBytes, StandardCharsets.UTF_8).replaceAll("\\s+", "");
        }
        return Base64.getEncoder().encodeToString(certBytes);
    }

    private boolean isValidBase64Ascii(byte[] bytes) {
        int nonWhitespaceCount = 0;
        for (byte b : bytes) {
            if (b == '\r' || b == '\n' || b == ' ' || b == '\t') {
                continue;
            }
            boolean validChar = (b >= 'A' && b <= 'Z')
                    || (b >= 'a' && b <= 'z')
                    || (b >= '0' && b <= '9')
                    || b == '+' || b == '/' || b == '=';
            if (!validChar) {
                return false;
            }
            nonWhitespaceCount++;
        }
        if (nonWhitespaceCount == 0 || nonWhitespaceCount % 4 != 0) {
            return false;
        }
        try {
            String candidate = new String(bytes, StandardCharsets.UTF_8).replaceAll("\\s+", "");
            Base64.getDecoder().decode(candidate);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private String normalizeProxyAddresses(String[] proxyAddresses) {
        if (proxyAddresses == null || proxyAddresses.length == 0) {
            return "";
        }
        return Arrays.stream(proxyAddresses)
                .filter(StringUtils::isNotBlank)
                .map(addr -> addr.replaceAll("(?i)smtp:", "").trim())
                .filter(StringUtils::isNotBlank)
                .sorted(String.CASE_INSENSITIVE_ORDER)
                .collect(Collectors.joining(","));
    }

    private String normalizeProxyAddressesString(String proxyAddresses) {
        if (StringUtils.isBlank(proxyAddresses)) {
            return "";
        }
        return normalizeProxyAddresses(proxyAddresses.split(","));
    }

    private String formatTimestampOrNow(Instant instant) {
        return LDAP_TIMESTAMP_FORMAT.format(instant != null ? instant : Instant.now());
    }

    private String normalizeEmail(String email) {
        return StringUtils.trimToEmpty(email).toLowerCase(Locale.ROOT);
    }

    private String toCleanString(Object value) {
        return value == null ? "" : value.toString().trim();
    }

    private String toNullableString(Object value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.toString().trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private void dumpLdifIfDebug(String filePath, DirContextAdapter context) {
        if (!logger.isDebugEnabled()) {
            return;
        }
        try {
            Path path = Paths.get(filePath);
            if (path.getParent() != null) {
                Files.createDirectories(path.getParent());
            }
            Files.writeString(path, LdifUtils.toLdif(context));
        } catch (NamingException | IOException e) {
            logger.warn("Failed to write debug LDIF to {}: {}", filePath, e.getMessage());
        }
    }

    private String getLocalPart(String smtpAddress) {
        String trimmed = StringUtils.trimToNull(smtpAddress);
        if (trimmed == null) {
            return null;
        }

        try {
            InternetAddress address = new InternetAddress(trimmed);
            String parsed = address.getAddress();
            int atIndex = parsed != null ? parsed.indexOf('@') : -1;
            if (atIndex > 0) {
                return parsed.substring(0, atIndex).toLowerCase(Locale.ROOT);
            }
            logger.warn("SMTP address '{}' does not contain a valid local part", smtpAddress);
        } catch (AddressException ae) {
            logger.error("Cannot find local part from '{}'", smtpAddress, ae);
        }
        return null;
    }

    private String[] extractOus(String dnString) throws InvalidNameException {
        if (StringUtils.isBlank(dnString)) {
            return new String[0];
        }
        LdapName dn = new LdapName(dnString);
        List<String> ouList = new ArrayList<>();

        for (int i = dn.size() - 1; i >= 0; i--) {
            Rdn rdn = dn.getRdn(i);
            if ("OU".equalsIgnoreCase(rdn.getType())) {
                String value = rdn.getValue().toString();
                ouList.add("Users".equalsIgnoreCase(value) ? "User" : value);
            }
        }
        return ouList.toArray(new String[0]);
    }

    private static int parseIntOrDefault(String value, int defaultValue) {
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private void logEntering() {
        logger.log(Level.TRACE, Constants.Logging.ENTERING + LogUtils.getCurrentClassName() + "." + LogUtils.getCurrentMethodName());
    }
}