package com.ctg.innovic.cmmpdi.dirsync.service.impl;

import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapGroup;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPExchangeLdapUser;
import com.ctg.innovic.cmmpdi.dirsync.utils.Constants;
import com.ctg.innovic.cmmpdi.dirsync.utils.LdapPagingUtils;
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
import org.springframework.ldap.support.LdapUtils;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class CMMPDILdapUserService {

    private static final Logger logger = LogManager.getLogger(CMMPDILdapUserService.class);
    private static final DateTimeFormatter LDAP_TIMESTAMP_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss.S'Z'").withZone(ZoneOffset.UTC);

    /**
     * Matches ApacheDS's TelephoneNumberSyntaxChecker (OID 1.3.6.1.4.1.1466.115.121.1.50):
     * optional leading '+', digits, spaces, hyphens, parentheses, commas, and slashes (no letters).
     */
    private static final Pattern APACHEDS_TELEPHONE_PATTERN =
            Pattern.compile("^\\s*\\+?\\s*(?:\\([0-9\\- ,/]+\\)|[0-9\\- ,/]+)+\\s*$");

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

    /**
     * Fetches all {@code inetOrgPerson} user entries under the specified CMMP-DI OU using paged search.
     * If the OU does not yet exist on the target LDAP server, the missing OU hierarchy is created
     * (unless {@code execution.dryrun=true}) and an empty list is returned.
     */
    public List<CMMPDILdapUser> getAllUserUnderParamOU(@NotNull String pOU) {
        logEntering();

        logger.info("Trying to fetch CMMP-DI directory users under OU {}", LogUtils.sanitize(pOU));

        LdapQuery query = LdapQueryBuilder.query()
                .base(pOU)
                .where(Constants.LdapField.OBJECT_CLASS).is("inetOrgPerson");

        logger.debug("LDAP Base DN: {}, filter: {}", query.base(), query.filter());

        List<CMMPDILdapUser> result;
        try {
            result = LdapPagingUtils.findAllPaged(ldapTemplate, query, CMMPDILdapUser.class);
        } catch (NameNotFoundException e) {
            logger.warn("OU {} does not exist. Creating OU hierarchy.", LogUtils.sanitize(pOU));
            createOuHierarchyIfNotExists(pOU);
            result = Collections.emptyList();
        }
        logger.info("{} users have been fetched from directory", String.format("%06d", result.size()));

        return result;
    }

    /**
     * Upserts a CMMP Exchange user into CMMP-DI BDO:
     * <ol>
     *   <li>Normalizes {@code mail} to lowercase; skips entries with blank SMTP.</li>
     *   <li>If a CMMP-DI user with the same SMTP already exists in cache, runs attribute diff/update.</li>
     *   <li>If a CMMP-DI group currently holds that SMTP, backs up and deletes the colliding group first.</li>
     *   <li>Otherwise transforms the Exchange DTO and binds a new {@code inetOrgPerson}/{@code user} entry.</li>
     * </ol>
     */
    public boolean createOrUpdateCMMPDIUser(@NotNull CMMPExchangeLdapUser exchangeUser) throws NamingException {
        logEntering();

        String smtp = normalizeEmail(exchangeUser.getMail());
        if (smtp.isEmpty()) {
            logger.warn("Skipping user with blank SMTP address, original DN = {}", LogUtils.sanitize(exchangeUser.getDn()));
            return false;
        }

        // Branch 1: Existing user found in cache -> update attributes if eligible (extAttr3 in 0..3)
        CMMPDILdapUser existingUser = this.cmmpdiLdapCacheService.getCMMPDIUserDnBySMTP(smtp);
        if (existingUser != null) {
            logger.debug("Cache hit for user smtp='{}' at DN='{}'; evaluating update",
                    LogUtils.sanitize(smtp), LogUtils.sanitize(existingUser.getDn()));
            return updateCMMPDIUser(exchangeUser, existingUser);
        }

        // Branch 2: SMTP collision with an existing group -> remove group before creating user
        CMMPDILdapGroup existingGroup = cmmpdiLdapCacheService.getCMMPDIGroupDnBySMTP(smtp);
        if (existingGroup != null) {
            logger.info("Detected SMTP address {} already used by group {}, removing group object.",
                    LogUtils.sanitize(smtp), LogUtils.sanitize(existingGroup.getDn()));

            if (executionDryrun) {
                logger.debug("[DryRun] Skipping colliding group deletion for DN='{}'",
                        LogUtils.sanitize(existingGroup.getDn()));
            } else {
                if (!cmmpdiLdapQueryService.deleteCMMPDIBDOObjectByGroup(existingGroup)) {
                    logger.error("Failed to remove colliding group {} for SMTP {}; aborting user creation.",
                            LogUtils.sanitize(existingGroup.getDn()), LogUtils.sanitize(smtp));
                    return false;
                }
                cmmpdiLdapCacheService.removeGroupCache(existingGroup);
            }
        }

        // Branch 3: New user -> transform Exchange attributes and bind under target CMMP-DI OU
        logger.info("Going to create user object with SMTP address = {}, original DN = {}",
                LogUtils.sanitize(smtp), LogUtils.sanitize(exchangeUser.getDn()));
        return createCMMPDIUser(transformToCMMPDIUser(exchangeUser, null));
    }

    /**
     * Deletes a CMMP-DI BDO user that no longer exists in source Exchange LDAP:
     * <ol>
     *   <li>Skips DI-native users ({@code extensionAttribute3} outside {@code [0..3]}).</li>
     *   <li>Respects {@code execution.dryrun=true} without modifying LDAP or writing backups.</li>
     *   <li>Backs up the entry (excluding {@code password}) via {@link CMMPDILdapQueryService#deleteCMMPDIBDOObjectByUser},
     *       unbinds it from LDAP, and evicts it from {@link CMMPDILdapCacheService}.</li>
     * </ol>
     */
    public boolean deleteCMMPDIBDOUser(@NotNull CMMPDILdapUser cmmpdiUser) {
        logEntering();

        if (StringUtils.isBlank(cmmpdiUser.getDn())) {
            logger.warn("Cannot delete BDO user with blank DN (email={})", LogUtils.sanitize(cmmpdiUser.getEmail()));
            return false;
        }

        int extAttr3 = parseIntOrDefault(cmmpdiUser.getExtensionAttribute3(), -1);
        if (extAttr3 < 0 || extAttr3 > 3) {
            logger.debug("Skipping delete for BDO user smtp='{}' (DN='{}') because extensionAttribute3='{}' is outside [0..3]",
                    LogUtils.sanitize(cmmpdiUser.getEmail()),
                    LogUtils.sanitize(cmmpdiUser.getDn()),
                    LogUtils.sanitize(cmmpdiUser.getExtensionAttribute3()));
            return false;
        }

        logger.info("Going to delete BDO user object smtp='{}', DN='{}', dryRun={}",
                LogUtils.sanitize(cmmpdiUser.getEmail()),
                LogUtils.sanitize(cmmpdiUser.getDn()),
                executionDryrun);

        if (executionDryrun) {
            logger.debug("[DryRun] Skipping BDO user deletion for DN='{}'", LogUtils.sanitize(cmmpdiUser.getDn()));
            return true;
        }

        boolean deleted = cmmpdiLdapQueryService.deleteCMMPDIBDOObjectByUser(cmmpdiUser);
        if (deleted) {
            cmmpdiLdapCacheService.removeUserCache(cmmpdiUser);
        }
        return deleted;
    }

    public boolean deleteCMMPDIUserByDN(@NotNull CMMPDILdapUser cmmpdiUser) {
        logEntering();

        if (StringUtils.isBlank(cmmpdiUser.getDn())) {
            logger.warn("Cannot delete user with blank DN (email={})", LogUtils.sanitize(cmmpdiUser.getEmail()));
            return false;
        }

        Name dn = LdapNameBuilder.newInstance(cmmpdiUser.getDn()).build();
        logger.info("Going to delete user object with DN '{}' from WGD", LogUtils.sanitize(dn));

        if (executionDryrun) {
            return true;
        }

        try {
            ldapTemplate.unbind(dn);
            return true;
        } catch (NameNotFoundException e) {
            logger.warn("User DN '{}' already absent during delete", LogUtils.sanitize(dn));
            return true;
        } catch (Exception e) {
            logger.error("Failed to delete user DN '{}': {}", LogUtils.sanitize(dn), e.getMessage(), e);
            return false;
        }
    }

    // -------------------------------------------------------------------------
    // Creation & Update Workflows
    // -------------------------------------------------------------------------

    protected boolean createCMMPDIUser(CMMPExchangeLdapUser exchangeUser) throws NamingException {
        return createCMMPDIUser(transformToCMMPDIUser(exchangeUser, null));
    }

    /**
     * Builds a new CMMP-DI BDO {@code inetOrgPerson}/{@code user} entry from the transformed DTO:
     * <ol>
     *   <li>Derives {@code cn} from the email local-part and builds the target DN under {@code ou=BDO,ou=CMMPDI-BDOs}.</li>
     *   <li>Populates {@code ouPath}, target {@code distinguishedName}, and creation timestamps.</li>
     *   <li>Ensures parent OUs exist, then binds (or updates on collision) and refreshes the cache.</li>
     * </ol>
     */
    protected boolean createCMMPDIUser(CMMPDILdapUser user) throws NamingException {
        String cn = getLocalPart(user.getEmail());
        if (cn == null) {
            logger.error("Cannot create BDO user: invalid or missing email '{}'", LogUtils.sanitize(user.getEmail()));
            return false;
        }

        // Reconstruct target OU hierarchy under ou=BDO,ou=CMMPDI-BDOs from the source DN's OUs
        LdapNameBuilder builder = LdapNameBuilder.newInstance(Constants.LdapOu.BDO);
        String[] ous = extractOus(user.getDn());
        logger.debug("OU array = {}", Arrays.toString(ous));

        // Skip the outermost "CMMPBDOs" OU (index ous.length - 1) since Constants.LdapOu.BDO replaces it
        for (int i = ous.length - 2; i >= 0; i--) {
            builder.add("ou", ous[i]);
        }
        Name dn = builder.add("cn", cn).build();

        DirContextAdapter context = buildBaseUserContext(dn, cn, user);
        context.setAttributeValues(Constants.LdapField.OU_PATH, buildOuPaths(dn));
        context.setAttributeValue(Constants.LdapField.DISTINGUISHED_NAME, dn.toString());
        setAttributeIfNotBlank(context, Constants.LdapField.EXTENSION_ATTRIBUTE_7, user.getExtensionAttribute7());
        context.setAttributeValue(Constants.LdapField.WHEN_CREATED, formatTimestampOrNow(user.getWhenCreatedInstant()));
        context.setAttributeValue(Constants.LdapField.WHEN_CHANGED, formatTimestampOrNow(user.getWhenChangedInstant()));

        createParentOuHierarchyIfNotExists(dn);
        return bindAndCacheUser(context, user.getEmail(), false);
    }

    public boolean createWGDCMMPDIUser(@NotNull CMMPDILdapUser user) throws NamingException {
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

    /**
     * Updates an existing WGD user from its corresponding BDO user by diffing attributes,
     * logging changed fields (before/current), and preserving WGD-specific attributes
     * ({@code userAccountControl=514}, {@code acctStatus=D}, {@code ouPath}, {@code memberOf}).
     */
    public boolean updateWGDCMMPDIUser(@NotNull CMMPDILdapUser bdoUser) throws NamingException {
        logEntering();

        String smtp = normalizeEmail(bdoUser.getEmail());
        String localPart = getLocalPart(smtp);
        if (localPart == null) {
            logger.error("Cannot update WGD user: invalid or missing email '{}'", LogUtils.sanitize(bdoUser.getEmail()));
            return false;
        }

        String cn = "wgd_" + localPart;
        Name dn = LdapNameBuilder.newInstance()
                .add("OU", "CMMPDI-BDOs")
                .add("OU", "WGD")
                .add("OU", "User")
                .add("cn", cn)
                .build();

        DirContextOperations existing;
        try {
            existing = ldapTemplate.lookupContext(dn);
        } catch (NameNotFoundException e) {
            logger.warn("WGD user '{}' not found during update; creating it instead.", LogUtils.sanitize(dn));
            return createWGDCMMPDIUser(bdoUser);
        } catch (Exception e) {
            logger.error("Failed to lookup WGD user '{}': {}", LogUtils.sanitize(dn), e.getMessage(), e);
            return false;
        }

        List<ModificationItem> mods = new ArrayList<>();

        addDiffIfChanged(mods, Constants.LdapField.MAIL,
                smtp, normalizeEmail(existing.getStringAttribute(Constants.LdapField.MAIL)));
        addDiffIfChanged(mods, Constants.LdapField.SN,
                toCleanString(bdoUser.getSurname()), toCleanString(existing.getStringAttribute(Constants.LdapField.SN)));
        addDiffIfChanged(mods, Constants.LdapField.GIVEN_NAME,
                toCleanString(bdoUser.getFirstName()), toCleanString(existing.getStringAttribute(Constants.LdapField.GIVEN_NAME)));
        addDiffIfChanged(mods, Constants.LdapField.DISPLAY_NAME,
                toCleanString(bdoUser.getDisplayName()), toCleanString(existing.getStringAttribute(Constants.LdapField.DISPLAY_NAME)));
        addTelephoneDiffIfChanged(mods, Constants.LdapField.TELEPHONE_NUMBER,
                toCleanString(bdoUser.getTelephoneNumber()),
                toCleanString(existing.getStringAttribute(Constants.LdapField.TELEPHONE_NUMBER)), smtp);
        addDiffIfChanged(mods, Constants.LdapField.TITLE,
                toCleanString(bdoUser.getTitle()), toCleanString(existing.getStringAttribute(Constants.LdapField.TITLE)));
        addDiffIfChanged(mods, Constants.LdapField.PHYSICAL_DELIVERY_OFFICE_NAME,
                toCleanString(bdoUser.getPhysicalDeliveryOfficeName()),
                toCleanString(existing.getStringAttribute(Constants.LdapField.PHYSICAL_DELIVERY_OFFICE_NAME)));
        addDiffIfChanged(mods, Constants.LdapField.DESCRIPTION,
                toCleanString(bdoUser.getDescription()), toCleanString(existing.getStringAttribute(Constants.LdapField.DESCRIPTION)));
        addDiffIfChanged(mods, Constants.LdapField.DEPARTMENT,
                toCleanString(bdoUser.getDepartment()), toCleanString(existing.getStringAttribute(Constants.LdapField.DEPARTMENT)));
        addDiffIfChanged(mods, Constants.LdapField.POST_OFFICE_BOX,
                toCleanString(bdoUser.getPostOfficeBox()), toCleanString(existing.getStringAttribute(Constants.LdapField.POST_OFFICE_BOX)));
        addTelephoneDiffIfChanged(mods, Constants.LdapField.HOME_PHONE,
                toCleanString(bdoUser.getHomePhone()),
                toCleanString(existing.getStringAttribute(Constants.LdapField.HOME_PHONE)), smtp);
        addTelephoneDiffIfChanged(mods, Constants.LdapField.PAGER,
                toCleanString(bdoUser.getPager()),
                toCleanString(existing.getStringAttribute(Constants.LdapField.PAGER)), smtp);
        addDiffIfChanged(mods, Constants.LdapField.WWW_HOME_PAGE,
                toCleanString(bdoUser.getwWWHomePage()), toCleanString(existing.getStringAttribute(Constants.LdapField.WWW_HOME_PAGE)));
        addDiffIfChanged(mods, Constants.LdapField.COUNTRY_CODE,
                toCleanString(bdoUser.getCountryCode()), toCleanString(existing.getStringAttribute(Constants.LdapField.COUNTRY_CODE)));
        addDiffIfChanged(mods, Constants.LdapField.EXTENSION_ATTRIBUTE_1,
                toCleanString(bdoUser.getExtensionAttribute1()), toCleanString(existing.getStringAttribute(Constants.LdapField.EXTENSION_ATTRIBUTE_1)));
        addDiffIfChanged(mods, Constants.LdapField.EXTENSION_ATTRIBUTE_3,
                toCleanString(bdoUser.getExtensionAttribute3()), toCleanString(existing.getStringAttribute(Constants.LdapField.EXTENSION_ATTRIBUTE_3)));
        addDiffIfChanged(mods, Constants.LdapField.EXTENSION_ATTRIBUTE_4,
                toCleanString(bdoUser.getExtensionAttribute4()), toCleanString(existing.getStringAttribute(Constants.LdapField.EXTENSION_ATTRIBUTE_4)));
        addDiffIfChanged(mods, Constants.LdapField.EXTENSION_ATTRIBUTE_5,
                toCleanString(bdoUser.getExtensionAttribute5()), toCleanString(existing.getStringAttribute(Constants.LdapField.EXTENSION_ATTRIBUTE_5)));
        addDiffIfChanged(mods, Constants.LdapField.EXTENSION_ATTRIBUTE_7,
                toCleanString(bdoUser.getExtensionAttribute7()), toCleanString(existing.getStringAttribute(Constants.LdapField.EXTENSION_ATTRIBUTE_7)));
        addDiffIfChanged(mods, Constants.LdapField.EXTENSION_ATTRIBUTE_10,
                toCleanString(bdoUser.getExtensionAttribute10()), toCleanString(existing.getStringAttribute(Constants.LdapField.EXTENSION_ATTRIBUTE_10)));
        addDiffIfChanged(mods, Constants.LdapField.EXTENSION_ATTRIBUTE_11,
                toCleanString(bdoUser.getExtensionAttribute11()), toCleanString(existing.getStringAttribute(Constants.LdapField.EXTENSION_ATTRIBUTE_11)));
        addDiffIfChanged(mods, Constants.LdapField.EXTENSION_ATTRIBUTE_12,
                toCleanString(bdoUser.getExtensionAttribute12()), toCleanString(existing.getStringAttribute(Constants.LdapField.EXTENSION_ATTRIBUTE_12)));
        addDiffIfChanged(mods, Constants.LdapField.PROXY_ADDRESSES,
                normalizeProxyAddressesString(bdoUser.getProxyAddresses()),
                normalizeProxyAddressesString(existing.getStringAttribute(Constants.LdapField.PROXY_ADDRESSES)));
        addDiffIfChanged(mods, Constants.LdapField.HIDE_FROM_ADDRESS_LISTS,
                toCleanString(bdoUser.getHideFromAddressLists()),
                toCleanString(existing.getStringAttribute(Constants.LdapField.HIDE_FROM_ADDRESS_LISTS)));

        String bdoUserCert = normalizeStoredCertToBase64(bdoUser.getUserCert());
        String existingUserCert = normalizeStoredCertToBase64(
                toByteArray(existing.getObjectAttribute(Constants.LdapField.USER_CERT)));
        addDiffIfChanged(mods, Constants.LdapField.USER_CERT, bdoUserCert, existingUserCert);

        String bdoGCert = normalizeStoredCertToBase64(bdoUser.getgCert());
        String existingGCert = normalizeStoredCertToBase64(
                toByteArray(existing.getObjectAttribute(Constants.LdapField.G_CERT)));
        addDiffIfChanged(mods, Constants.LdapField.G_CERT, bdoGCert, existingGCert);

        if (mods.isEmpty()) {
            logger.debug("No difference detected for WGD user '{}'", LogUtils.sanitize(smtp));
            return true;
        }

        for (ModificationItem mod : mods) {
            String field = mod.getAttribute().getID();
            String currentVal = extractAttrStringValue(mod.getAttribute());
            String beforeVal = toCleanString(existing.getStringAttribute(field));
            logger.info("WGD field changed for user '{}' (DN='{}'): field='{}', before='{}', current='{}'",
                    LogUtils.sanitize(smtp),
                    LogUtils.sanitize(dn),
                    LogUtils.sanitize(field),
                    LogUtils.redactIfSensitive(field, beforeVal),
                    LogUtils.redactIfSensitive(field, currentVal));
        }

        // Preserve existing WGD memberOf attribute if present
        String[] existingMemberOf = existing.getStringAttributes(Constants.LdapField.MEMBER_OF);
        if (existingMemberOf != null) {
            List<String> cleanMemberOf = cleanMultiValuedList(Arrays.asList(existingMemberOf));
            if (!cleanMemberOf.isEmpty()) {
                BasicAttribute memberOfAttr = new BasicAttribute(Constants.LdapField.MEMBER_OF);
                cleanMemberOf.forEach(memberOfAttr::add);
                mods.add(new ModificationItem(DirContext.REPLACE_ATTRIBUTE, memberOfAttr));
            }
        }

        mods.add(new ModificationItem(DirContext.REPLACE_ATTRIBUTE,
                new BasicAttribute(Constants.LdapField.WHEN_CHANGED, LDAP_TIMESTAMP_FORMAT.format(Instant.now()))));

        logger.debug("Prepared {} WGD user modification(s) for DN='{}', dryRun={}",
                mods.size(), LogUtils.sanitize(dn), executionDryrun);

        if (executionDryrun) {
            logger.debug("[DryRun] Skipping LDAP modifyAttributes for WGD user DN='{}'", LogUtils.sanitize(dn));
            return true;
        }

        try {
            ldapTemplate.modifyAttributes(dn, mods.toArray(new ModificationItem[0]));
            return true;
        } catch (Exception e) {
            logger.error("Failed to update WGD user '{}': {}", LogUtils.sanitize(dn), e.getMessage(), e);
            return false;
        }
    }

    private byte[] toByteArray(Object raw) {
        if (raw instanceof byte[]) {
            return (byte[]) raw;
        }
        if (raw instanceof String) {
            return ((String) raw).getBytes(StandardCharsets.UTF_8);
        }
        return null;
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
        } else {
            logger.debug("Skipping update for user smtp='{}' (DN='{}') because extensionAttribute3='{}' is outside [0..3]",
                    LogUtils.sanitize(cmmpdiUser.getEmail()),
                    LogUtils.sanitize(cmmpdiUser.getDn()),
                    LogUtils.sanitize(cmmpdiUser.getExtensionAttribute3()));
        }
        return true;
    }

    private void updateUserAttributes(CMMPExchangeLdapUser exchangeUser, CMMPDILdapUser cmmpdiUser) {
        logEntering();

        Name dn = LdapNameBuilder.newInstance(cmmpdiUser.getDn()).build();
        logger.debug("Going to update user attributes for smtp='{}', DN='{}'...",
                LogUtils.sanitize(cmmpdiUser.getEmail()), LogUtils.sanitize(dn));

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

        addTelephoneDiffIfChanged(mods, Constants.LdapField.TELEPHONE_NUMBER,
                toCleanString(exchangeUser.getTelephoneNumber()),
                toCleanString(cmmpdiUser.getTelephoneNumber()),
                cmmpdiUser.getEmail());

        addDiffIfChanged(mods, Constants.LdapField.PHYSICAL_DELIVERY_OFFICE_NAME,
                toCleanString(exchangeUser.getPhysicalDeliveryOfficeName()),
                toCleanString(cmmpdiUser.getPhysicalDeliveryOfficeName()));

        addDiffIfChanged(mods, Constants.LdapField.DESCRIPTION,
                toCleanString(exchangeUser.getDescription()),
                toCleanString(cmmpdiUser.getDescription()));

        addDiffIfChanged(mods, Constants.LdapField.DEPARTMENT,
                toCleanString(exchangeUser.getDepartment()),
                toCleanString(cmmpdiUser.getDepartment()));

        addDiffIfChanged(mods, Constants.LdapField.POST_OFFICE_BOX,
                toCleanString(exchangeUser.getPostOfficeBox()),
                toCleanString(cmmpdiUser.getPostOfficeBox()));

        addTelephoneDiffIfChanged(mods, Constants.LdapField.HOME_PHONE,
                toCleanString(exchangeUser.getHomePhone()),
                toCleanString(cmmpdiUser.getHomePhone()),
                cmmpdiUser.getEmail());

        addTelephoneDiffIfChanged(mods, Constants.LdapField.PAGER,
                toCleanString(exchangeUser.getPager()),
                toCleanString(cmmpdiUser.getPager()),
                cmmpdiUser.getEmail());

        addDiffIfChanged(mods, Constants.LdapField.WWW_HOME_PAGE,
                toCleanString(exchangeUser.getwWWHomePage()),
                toCleanString(cmmpdiUser.getwWWHomePage()));

        addDiffIfChanged(mods, Constants.LdapField.COUNTRY_CODE,
                toCleanString(exchangeUser.getCountryCode()),
                toCleanString(cmmpdiUser.getCountryCode()));

        addDiffIfChanged(mods, Constants.LdapField.PROXY_ADDRESSES,
                normalizeProxyAddresses(exchangeUser.getProxyAddresses()),
                normalizeProxyAddressesString(cmmpdiUser.getProxyAddresses()));

        addDiffIfChanged(mods, Constants.LdapField.EXTENSION_ATTRIBUTE_1,
                toCleanString(exchangeUser.getExtensionAttribute1()),
                toCleanString(cmmpdiUser.getExtensionAttribute1()));

        addDiffIfChanged(mods, Constants.LdapField.EXTENSION_ATTRIBUTE_3,
                toCleanString(exchangeUser.getExtensionAttribute3()),
                toCleanString(cmmpdiUser.getExtensionAttribute3()));

        addDiffIfChanged(mods, Constants.LdapField.EXTENSION_ATTRIBUTE_4,
                toCleanString(exchangeUser.getExtensionAttribute4()),
                toCleanString(cmmpdiUser.getExtensionAttribute4()));

        addDiffIfChanged(mods, Constants.LdapField.EXTENSION_ATTRIBUTE_5,
                toCleanString(exchangeUser.getExtensionAttribute5()),
                toCleanString(cmmpdiUser.getExtensionAttribute5()));

        addDiffIfChanged(mods, Constants.LdapField.EXTENSION_ATTRIBUTE_7,
                toCleanString(exchangeUser.getExtensionAttribute7()),
                toCleanString(cmmpdiUser.getExtensionAttribute7()));

        addDiffIfChanged(mods, Constants.LdapField.EXTENSION_ATTRIBUTE_10,
                toCleanString(exchangeUser.getExtensionAttribute10()),
                toCleanString(cmmpdiUser.getExtensionAttribute10()));

        addDiffIfChanged(mods, Constants.LdapField.EXTENSION_ATTRIBUTE_11,
                toCleanString(exchangeUser.getExtensionAttribute11()),
                toCleanString(cmmpdiUser.getExtensionAttribute11()));

        addDiffIfChanged(mods, Constants.LdapField.EXTENSION_ATTRIBUTE_12,
                toCleanString(exchangeUser.getExtensionAttribute12()),
                toCleanString(cmmpdiUser.getExtensionAttribute12()));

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

        // Step 1-2: If no attribute difference was detected, skip target LDAP read/update.
        if (mods.isEmpty()) {
            logger.info("No difference is detected for user object '{}'", LogUtils.sanitize(exchangeUser.getMail()));
            return;
        }

        // Step 5: Log what fields have been changed (before = CMMP-DI, current = CMMP Exchange).
        for (ModificationItem mod : mods) {
            String field = mod.getAttribute().getID();
            String currentVal = extractAttrStringValue(mod.getAttribute());
            String beforeVal = getTargetFieldValue(cmmpdiUser, field);
            logger.info("Field changed for user '{}' (DN='{}'): field='{}', before='{}', current='{}'",
                    LogUtils.sanitize(cmmpdiUser.getEmail()),
                    LogUtils.sanitize(dn),
                    LogUtils.sanitize(field),
                    LogUtils.redactIfSensitive(field, beforeVal),
                    LogUtils.redactIfSensitive(field, currentVal));
        }

        // Step 3-4: Read the target image's memberOf field from target LDAP and include it
        // in the modification payload so existing target group memberships are preserved.
        List<String> targetMemberOf = readTargetMemberOf(dn, cmmpdiUser);
        if (!targetMemberOf.isEmpty()) {
            BasicAttribute memberOfAttr = new BasicAttribute(Constants.LdapField.MEMBER_OF);
            for (String groupDn : targetMemberOf) {
                memberOfAttr.add(groupDn);
            }
            mods.add(new ModificationItem(DirContext.REPLACE_ATTRIBUTE, memberOfAttr));
            logger.debug("Preserving {} target memberOf value(s) for DN='{}'",
                    targetMemberOf.size(), LogUtils.sanitize(dn));
        }

        mods.add(new ModificationItem(DirContext.REPLACE_ATTRIBUTE,
                new BasicAttribute(Constants.LdapField.WHEN_CHANGED, LDAP_TIMESTAMP_FORMAT.format(Instant.now()))));

        logger.debug("Prepared {} attribute modification(s) for DN='{}', dryRun={}",
                mods.size(), LogUtils.sanitize(dn), executionDryrun);

        // Step 6: Execute LDAP update on target CMMP-DI LDAP.
        if (executionDryrun) {
            logger.debug("[DryRun] Skipping LDAP modifyAttributes for DN='{}'", LogUtils.sanitize(dn));
        } else {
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
        target.setDescription(src.getDescription());
        target.setDepartment(src.getDepartment());
        target.setPostOfficeBox(src.getPostOfficeBox());
        target.setHomePhone(src.getHomePhone());
        target.setPager(src.getPager());
        target.setwWWHomePage(src.getwWWHomePage());
        target.setCountryCode(toNullableString(src.getCountryCode()));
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
        target.setExtensionAttribute4(toNullableString(src.getExtensionAttribute4()));
        target.setExtensionAttribute5(toNullableString(src.getExtensionAttribute5()));
        target.setExtensionAttribute7(toNullableString(src.getExtensionAttribute7()));
        target.setExtensionAttribute10(toNullableString(src.getExtensionAttribute10()));
        target.setExtensionAttribute11(toNullableString(src.getExtensionAttribute11()));
        target.setExtensionAttribute12(toNullableString(src.getExtensionAttribute12()));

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
        setTelephoneAttributeIfValid(context, Constants.LdapField.TELEPHONE_NUMBER, user.getTelephoneNumber(), user.getEmail());
        setAttributeIfNotBlank(context, Constants.LdapField.TITLE, user.getTitle());
        setAttributeIfNotBlank(context, Constants.LdapField.PHYSICAL_DELIVERY_OFFICE_NAME, user.getPhysicalDeliveryOfficeName());
        setAttributeIfNotBlank(context, Constants.LdapField.DESCRIPTION, user.getDescription());
        setAttributeIfNotBlank(context, Constants.LdapField.DEPARTMENT, user.getDepartment());
        setAttributeIfNotBlank(context, Constants.LdapField.POST_OFFICE_BOX, user.getPostOfficeBox());
        setTelephoneAttributeIfValid(context, Constants.LdapField.HOME_PHONE, user.getHomePhone(), user.getEmail());
        setTelephoneAttributeIfValid(context, Constants.LdapField.PAGER, user.getPager(), user.getEmail());
        setAttributeIfNotBlank(context, Constants.LdapField.WWW_HOME_PAGE, user.getwWWHomePage());
        setAttributeIfNotBlank(context, Constants.LdapField.COUNTRY_CODE, user.getCountryCode());
        setAttributeIfNotBlank(context, Constants.LdapField.EXTENSION_ATTRIBUTE_1, user.getExtensionAttribute1());
        setAttributeIfNotBlank(context, Constants.LdapField.EXTENSION_ATTRIBUTE_3, user.getExtensionAttribute3());
        setAttributeIfNotBlank(context, Constants.LdapField.EXTENSION_ATTRIBUTE_4, user.getExtensionAttribute4());
        setAttributeIfNotBlank(context, Constants.LdapField.EXTENSION_ATTRIBUTE_5, user.getExtensionAttribute5());
        setAttributeIfNotBlank(context, Constants.LdapField.EXTENSION_ATTRIBUTE_10, user.getExtensionAttribute10());
        setAttributeIfNotBlank(context, Constants.LdapField.EXTENSION_ATTRIBUTE_11, user.getExtensionAttribute11());
        setAttributeIfNotBlank(context, Constants.LdapField.EXTENSION_ATTRIBUTE_12, user.getExtensionAttribute12());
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

    /**
     * Returns {@code true} if {@code value} satisfies ApacheDS's Telephone Number syntax
     * (at least one digit, optional leading '+', digits/spaces/hyphens/parentheses/commas/slashes only;
     * rejects alphabetic letters such as {@code (DAA)221} that cause {@code ERR_13246_INVALID_VALUE_PER_SYNTAX}).
     */
    public static boolean isValidApacheDsTelephoneNumber(String value) {
        if (StringUtils.isBlank(value)) {
            return false;
        }
        String trimmed = value.trim();
        return APACHEDS_TELEPHONE_PATTERN.matcher(trimmed).matches()
                && trimmed.chars().anyMatch(Character::isDigit);
    }

    private void setTelephoneAttributeIfValid(
            DirContextAdapter context, String attrName, String value, String userIdentifier) {
        if (StringUtils.isBlank(value)) {
            return;
        }
        String trimmed = value.trim();
        if (!isValidApacheDsTelephoneNumber(trimmed)) {
            logger.warn("Skipping attribute '{}' for user '{}': value '{}' violates ApacheDS Telephone Number syntax",
                    LogUtils.sanitize(attrName), LogUtils.sanitize(userIdentifier), LogUtils.sanitize(trimmed));
            return;
        }
        context.setAttributeValue(attrName, trimmed);
    }

    private void addTelephoneDiffIfChanged(
            List<ModificationItem> mods,
            String attrName,
            String sourceVal,
            String targetVal,
            String userIdentifier) {
        if (StringUtils.isNotBlank(sourceVal) && !isValidApacheDsTelephoneNumber(sourceVal)) {
            logger.warn("Skipping attribute '{}' update for user '{}': value '{}' violates ApacheDS Telephone Number syntax",
                    LogUtils.sanitize(attrName), LogUtils.sanitize(userIdentifier), LogUtils.sanitize(sourceVal));
            return;
        }
        addDiffIfChanged(mods, attrName, sourceVal, targetVal);
    }

    public static String toBase64Cert(byte[] derBytes) {
        if (derBytes == null || derBytes.length == 0) {
            return null;
        }
        return Base64.getEncoder().encodeToString(derBytes);
    }

    private boolean bindAndCacheUser(DirContextAdapter context, String email, boolean skipIfExists)
            throws NamingException {
        logger.debug("Binding LDAP user DN='{}', smtp='{}', skipIfExists={}, dryRun={}",
                LogUtils.sanitize(context.getDn()), LogUtils.sanitize(email), skipIfExists, executionDryrun);
        if (executionDryrun) {
            return true;
        }

        String normalizedEmail = normalizeEmail(email);
        long startMs = System.currentTimeMillis();

        try {
            ldapTemplate.bind(context);
            logger.debug("Successfully bound LDAP user DN='{}' in {} ms",
                    LogUtils.sanitize(context.getDn()), System.currentTimeMillis() - startMs);
            if (!normalizedEmail.isEmpty()) {
                cmmpdiLdapCacheService.addUserCache(normalizedEmail);
            }
            return true;
        } catch (NameAlreadyBoundException e) {
            String causeMsg = extractCauseMessage(e);
            logger.debug("Bind collision (NameAlreadyBoundException) for user DN='{}' after {} ms: {}; delegating to handleExistingEntryOnBind",
                    LogUtils.sanitize(context.getDn()), System.currentTimeMillis() - startMs, LogUtils.sanitize(causeMsg));
            return handleExistingEntryOnBind(context, normalizedEmail, skipIfExists, causeMsg);
        } catch (UncategorizedLdapException e) {
            if (isAlreadyExistsError(e)) {
                String causeMsg = extractCauseMessage(e);
                logger.debug("Bind collision (already exists) for user DN='{}' after {} ms: {}; delegating to handleExistingEntryOnBind",
                        LogUtils.sanitize(context.getDn()), System.currentTimeMillis() - startMs, LogUtils.sanitize(causeMsg));
                return handleExistingEntryOnBind(context, normalizedEmail, skipIfExists, causeMsg);
            }
            logger.error("Failed to bind user {} (UncategorizedLdapException): {}",
                    LogUtils.sanitize(context.getDn()), e.getMessage(), e);
            return false;
        } catch (Exception e) {
            logger.error("Failed to bind user {}: {}", LogUtils.sanitize(context.getDn()), e.getMessage(), e);
            return false;
        }
    }

    private boolean handleExistingEntryOnBind(
            DirContextAdapter context, String normalizedEmail, boolean skipIfExists, String collisionReason) {
        if (skipIfExists) {
            logger.info("User {} already exists; skipping update as requested.", LogUtils.sanitize(context.getDn()));
            if (!normalizedEmail.isEmpty()) {
                cmmpdiLdapCacheService.addUserCache(normalizedEmail);
            }
            return true;
        }

        try {
            // 1. Check if an entry with the SAME mail already exists (mail is the unique key)
            DirContextOperations existingByMail = findExistingEntryByMail(context, normalizedEmail);
            if (existingByMail != null) {
                Attributes attrs = context.getAttributes();
                for (Attribute attr : Collections.list(attrs.getAll())) {
                    String name = attr.getID();
                    if (SKIP_ON_UPDATE.contains(name.toLowerCase(Locale.ROOT))) {
                        continue;
                    }
                    List<?> values = Collections.list(attr.getAll());
                    existingByMail.setAttributeValues(name, values.isEmpty() ? null : values.toArray());
                }

                logger.debug("Updating existing LDAP user with matching mail='{}' at DN '{}'",
                        LogUtils.sanitize(normalizedEmail), LogUtils.sanitize(existingByMail.getDn()));
                ldapTemplate.modifyAttributes(existingByMail);

                if (!normalizedEmail.isEmpty()) {
                    cmmpdiLdapCacheService.addUserCache(normalizedEmail);
                }
                return true;
            }

            // 2. No entry with the same mail exists — collision is on CN/DN (e.g., same local-part in another OU/domain).
            //    Append "_" + 4 random digits to CN and retry binding (up to 3 attempts).
            String baseCn = context.getStringAttribute(Constants.LdapField.CN);
            if (StringUtils.isBlank(baseCn)) {
                logger.error("Server reported entry already exists for DN '{}', but CN is blank and mail lookup returned no match. Server message: {}",
                        LogUtils.sanitize(context.getDn()), LogUtils.sanitize(collisionReason));
                return false;
            }

            final int maxSuffixAttempts = 3;
            for (int attempt = 1; attempt <= maxSuffixAttempts; attempt++) {
                String suffixedCn = baseCn + "_" + String.format("%04d", ThreadLocalRandom.current().nextInt(10000));
                DirContextAdapter retryContext = rebuildContextWithNewCn(context, suffixedCn);
                logger.warn("CN collision for mail='{}' at DN='{}' (server message: {}); retrying bind [{}/{}] with suffixed CN '{}' (new DN='{}')",
                        LogUtils.sanitize(normalizedEmail),
                        LogUtils.sanitize(context.getDn()),
                        LogUtils.sanitize(collisionReason),
                        attempt, maxSuffixAttempts,
                        LogUtils.sanitize(suffixedCn),
                        LogUtils.sanitize(retryContext.getDn()));
                try {
                    long retryStartMs = System.currentTimeMillis();
                    ldapTemplate.bind(retryContext);
                    logger.info("Successfully bound user mail='{}' with suffixed CN '{}' at DN='{}' in {} ms",
                            LogUtils.sanitize(normalizedEmail),
                            LogUtils.sanitize(suffixedCn),
                            LogUtils.sanitize(retryContext.getDn()),
                            System.currentTimeMillis() - retryStartMs);
                    if (!normalizedEmail.isEmpty()) {
                        cmmpdiLdapCacheService.addUserCache(normalizedEmail);
                    }
                    return true;
                } catch (NameAlreadyBoundException retryCollision) {
                    collisionReason = extractCauseMessage(retryCollision);
                    logger.debug("Suffixed CN '{}' also collided (attempt {}/{}): {}",
                            LogUtils.sanitize(suffixedCn), attempt, maxSuffixAttempts, LogUtils.sanitize(collisionReason));
                } catch (UncategorizedLdapException retryUncat) {
                    if (isAlreadyExistsError(retryUncat)) {
                        collisionReason = extractCauseMessage(retryUncat);
                        logger.debug("Suffixed CN '{}' also collided (attempt {}/{}): {}",
                                LogUtils.sanitize(suffixedCn), attempt, maxSuffixAttempts, LogUtils.sanitize(collisionReason));
                    } else {
                        logger.error("Failed to bind user '{}' with suffixed CN '{}': {}",
                                LogUtils.sanitize(normalizedEmail), LogUtils.sanitize(suffixedCn), retryUncat.getMessage(), retryUncat);
                        return false;
                    }
                }
            }

            logger.error("Exhausted {} suffixed-CN retry attempts for mail='{}' (original DN='{}'). Last server message: {}",
                    maxSuffixAttempts, LogUtils.sanitize(normalizedEmail),
                    LogUtils.sanitize(context.getDn()), LogUtils.sanitize(collisionReason));
            return false;
        } catch (Exception e) {
            logger.error("Failed to handle bind collision for user {}: {}", LogUtils.sanitize(context.getDn()), e.getMessage(), e);
            return false;
        }
    }

    /**
     * Looks up an existing target entry ONLY if it has the same {@code mail} address
     * (first checking the target DN, then searching across the directory by {@code mail}).
     */
    private DirContextOperations findExistingEntryByMail(DirContextAdapter context, String normalizedEmail) {
        if (StringUtils.isBlank(normalizedEmail)) {
            return null;
        }
        try {
            DirContextOperations atTargetDn = ldapTemplate.lookupContext(context.getDn());
            String existingMail = normalizeEmail(atTargetDn.getStringAttribute(Constants.LdapField.MAIL));
            if (normalizedEmail.equals(existingMail)) {
                logger.debug("findExistingEntryByMail: matched same mail='{}' at target DN='{}'",
                        LogUtils.sanitize(normalizedEmail), LogUtils.sanitize(context.getDn()));
                return atTargetDn;
            }
            logger.debug("findExistingEntryByMail: entry at target DN='{}' has different mail='{}' (expected '{}')",
                    LogUtils.sanitize(context.getDn()), LogUtils.sanitize(existingMail), LogUtils.sanitize(normalizedEmail));
        } catch (NameNotFoundException notFoundAtTargetDn) {
            logger.debug("findExistingEntryByMail: no entry at target DN='{}'; searching by mail='{}'",
                    LogUtils.sanitize(context.getDn()), LogUtils.sanitize(normalizedEmail));
        }

        LdapQuery mailQuery = LdapQueryBuilder.query()
                .where(Constants.LdapField.MAIL).is(normalizedEmail);
        List<DirContextOperations> mailMatches = ldapTemplate.search(
                mailQuery,
                (ContextMapper<DirContextOperations>) ctx -> (DirContextOperations) ctx
        );
        logger.debug("findExistingEntryByMail: search by mail='{}' returned {} match(es)",
                LogUtils.sanitize(normalizedEmail), mailMatches.size());
        if (!mailMatches.isEmpty()) {
            Name existingDn = mailMatches.get(0).getDn();
            logger.warn("User mail='{}' already exists under different DN '{}' (target was '{}'); updating in place.",
                    LogUtils.sanitize(normalizedEmail), LogUtils.sanitize(existingDn), LogUtils.sanitize(context.getDn()));
            return ldapTemplate.lookupContext(existingDn);
        }
        return null;
    }

    /**
     * Creates a copy of {@code original} with the RDN {@code cn} replaced by {@code newCn}
     * (and updates the {@code cn} and {@code distinguishedName} attributes to match).
     */
    private DirContextAdapter rebuildContextWithNewCn(DirContextAdapter original, String newCn) throws NamingException {
        LdapName origDn = LdapUtils.newLdapName(original.getDn());
        LdapName parentDn = origDn.size() > 1
                ? new LdapName(origDn.getRdns().subList(0, origDn.size() - 1))
                : LdapUtils.emptyLdapName();
        Name newDn = LdapNameBuilder.newInstance(parentDn).add("cn", newCn).build();

        DirContextAdapter copy = new DirContextAdapter(newDn);
        copy.setUpdateMode(false);
        Attributes attrs = original.getAttributes();
        for (Attribute attr : Collections.list(attrs.getAll())) {
            String id = attr.getID();
            if (Constants.LdapField.CN.equalsIgnoreCase(id)
                    || Constants.LdapField.DISTINGUISHED_NAME.equalsIgnoreCase(id)) {
                continue;
            }
            List<?> values = Collections.list(attr.getAll());
            if (!values.isEmpty()) {
                copy.setAttributeValues(id, values.toArray());
            }
        }
        copy.setAttributeValue(Constants.LdapField.CN, newCn);
        copy.setAttributeValue(Constants.LdapField.DISTINGUISHED_NAME, newDn.toString());
        return copy;
    }

    private String extractCauseMessage(org.springframework.ldap.NamingException ex) {
        Throwable cause = ex.getMostSpecificCause();
        return (cause != null && cause.getMessage() != null) ? cause.getMessage() : ex.getMessage();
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
        logger.debug("Detected {} difference, CMMP='{}', while CMMP-DI='{}'",
                LogUtils.sanitize(fieldName),
                LogUtils.redactIfSensitive(fieldName, srcVal),
                LogUtils.redactIfSensitive(fieldName, dstVal));
        // Empty string is invalid for many LDAP syntaxes; pass a valueless BasicAttribute to clear it
        BasicAttribute attribute = srcVal.isEmpty()
                ? new BasicAttribute(fieldName)
                : new BasicAttribute(fieldName, srcVal);
        mods.add(new ModificationItem(DirContext.REPLACE_ATTRIBUTE, attribute));
    }

    private List<String> readTargetMemberOf(Name dn, CMMPDILdapUser fallbackUser) {
        try {
            DirContextOperations targetEntry = ldapTemplate.lookupContext(dn);
            if (targetEntry != null) {
                String[] attrs = targetEntry.getStringAttributes(Constants.LdapField.MEMBER_OF);
                if (attrs != null) {
                    return cleanMultiValuedList(Arrays.asList(attrs));
                }
            }
        } catch (Exception e) {
            logger.warn("Could not lookup target memberOf for DN '{}': {}",
                    LogUtils.sanitize(dn), e.getMessage());
        }
        return cleanMultiValuedList(fallbackUser.getMemberOf());
    }

    private String extractAttrStringValue(Attribute attr) {
        try {
            Object val = attr.get();
            return val != null ? val.toString() : "";
        } catch (Exception e) {
            return "";
        }
    }

    private String getTargetFieldValue(CMMPDILdapUser target, String fieldName) {
        if (Constants.LdapField.DISPLAY_NAME.equals(fieldName)) return toCleanString(target.getDisplayName());
        if (Constants.LdapField.TITLE.equals(fieldName)) return toCleanString(target.getTitle());
        if (Constants.LdapField.SN.equals(fieldName)) return toCleanString(target.getSurname());
        if (Constants.LdapField.GIVEN_NAME.equals(fieldName)) return toCleanString(target.getFirstName());
        if (Constants.LdapField.TELEPHONE_NUMBER.equals(fieldName)) return toCleanString(target.getTelephoneNumber());
        if (Constants.LdapField.PHYSICAL_DELIVERY_OFFICE_NAME.equals(fieldName)) return toCleanString(target.getPhysicalDeliveryOfficeName());
        if (Constants.LdapField.DESCRIPTION.equals(fieldName)) return toCleanString(target.getDescription());
        if (Constants.LdapField.DEPARTMENT.equals(fieldName)) return toCleanString(target.getDepartment());
        if (Constants.LdapField.POST_OFFICE_BOX.equals(fieldName)) return toCleanString(target.getPostOfficeBox());
        if (Constants.LdapField.HOME_PHONE.equals(fieldName)) return toCleanString(target.getHomePhone());
        if (Constants.LdapField.PAGER.equals(fieldName)) return toCleanString(target.getPager());
        if (Constants.LdapField.WWW_HOME_PAGE.equals(fieldName)) return toCleanString(target.getwWWHomePage());
        if (Constants.LdapField.COUNTRY_CODE.equals(fieldName)) return toCleanString(target.getCountryCode());
        if (Constants.LdapField.PROXY_ADDRESSES.equals(fieldName)) return normalizeProxyAddressesString(target.getProxyAddresses());
        if (Constants.LdapField.EXTENSION_ATTRIBUTE_1.equals(fieldName)) return toCleanString(target.getExtensionAttribute1());
        if (Constants.LdapField.EXTENSION_ATTRIBUTE_3.equals(fieldName)) return toCleanString(target.getExtensionAttribute3());
        if (Constants.LdapField.EXTENSION_ATTRIBUTE_4.equals(fieldName)) return toCleanString(target.getExtensionAttribute4());
        if (Constants.LdapField.EXTENSION_ATTRIBUTE_5.equals(fieldName)) return toCleanString(target.getExtensionAttribute5());
        if (Constants.LdapField.EXTENSION_ATTRIBUTE_7.equals(fieldName)) return toCleanString(target.getExtensionAttribute7());
        if (Constants.LdapField.EXTENSION_ATTRIBUTE_10.equals(fieldName)) return toCleanString(target.getExtensionAttribute10());
        if (Constants.LdapField.EXTENSION_ATTRIBUTE_11.equals(fieldName)) return toCleanString(target.getExtensionAttribute11());
        if (Constants.LdapField.EXTENSION_ATTRIBUTE_12.equals(fieldName)) return toCleanString(target.getExtensionAttribute12());
        if (Constants.LdapField.HIDE_FROM_ADDRESS_LISTS.equals(fieldName)) return toCleanString(target.getHideFromAddressLists());
        if (Constants.LdapField.USER_CERT.equals(fieldName)) return normalizeStoredCertToBase64(target.getUserCert());
        if (Constants.LdapField.G_CERT.equals(fieldName)) return normalizeStoredCertToBase64(target.getgCert());
        return "";
    }

    private List<String> cleanMultiValuedList(List<String> values) {
        if (values == null || values.isEmpty()) {
            return Collections.emptyList();
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String v : values) {
            String trimmed = StringUtils.trimToNull(v);
            if (trimmed != null) {
                unique.add(trimmed);
            }
        }
        return new ArrayList<>(unique);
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

    private void createParentOuHierarchyIfNotExists(Name entryDn) {
        LdapName ldapName = LdapUtils.newLdapName(entryDn);
        if (ldapName.size() <= 1) {
            return;
        }
        LdapName parentDn = new LdapName(ldapName.getRdns().subList(0, ldapName.size() - 1));
        createOuHierarchyIfNotExists(parentDn);
    }

    private void createOuHierarchyIfNotExists(@NotNull String pOU) {
        if (StringUtils.isBlank(pOU)) {
            return;
        }
        createOuHierarchyIfNotExists(LdapUtils.newLdapName(pOU));
    }

    private void createOuHierarchyIfNotExists(@NotNull LdapName targetDn) {
        if (executionDryrun) {
            logger.info("[DryRun] Would ensure OU hierarchy exists: {}", targetDn);
            return;
        }

        LdapNameBuilder currentDnBuilder = LdapNameBuilder.newInstance();
        for (Rdn rdn : targetDn.getRdns()) {
            currentDnBuilder.add(rdn.getType(), rdn.getValue());

            if (!"ou".equalsIgnoreCase(rdn.getType())) {
                continue;
            }

            LdapName currentDn = currentDnBuilder.build();
            try {
                DirContextAdapter context = new DirContextAdapter(currentDn);
                context.setAttributeValues(Constants.LdapField.OBJECT_CLASS,
                        new String[]{"top", "organizationalUnit"});
                context.setAttributeValue("ou", rdn.getValue().toString());
                ldapTemplate.bind(context);
                logger.info("Created missing OU: {}", currentDn);
            } catch (NameAlreadyBoundException ignored) {
                // Parent OU already exists
            } catch (UncategorizedLdapException e) {
                if (!isAlreadyExistsError(e)) {
                    throw e;
                }
            }
        }
    }

    private String[] buildOuPaths(Name dn) {
        LdapName ldapName = LdapUtils.newLdapName(dn);
        List<String> paths = new ArrayList<>();
        paths.add("/");

        StringBuilder currentPath = new StringBuilder();
        for (Rdn rdn : ldapName.getRdns()) {
            if ("ou".equalsIgnoreCase(rdn.getType())) {
                String segment = normalizeOuSegment(rdn.getValue().toString());
                currentPath.append('/').append(segment);
                paths.add(currentPath.toString());
            }
        }
        return paths.toArray(new String[0]);
    }

    private String normalizeOuSegment(String segment) {
        if ("cmmpdi-bdos".equalsIgnoreCase(segment)) {
            return "CMMPDI-BDOs";
        }
        if ("bdo".equalsIgnoreCase(segment)) {
            return "BDO";
        }
        return segment;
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