package com.ctg.innovic.cmmpdi.dirsync.service.impl;

import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapGroup;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPExchangeLdapGroup;
import com.ctg.innovic.cmmpdi.dirsync.exception.DirSyncApplicationException;
import com.ctg.innovic.cmmpdi.dirsync.utils.Constants;
import com.ctg.innovic.cmmpdi.dirsync.utils.LdapPagingUtils;
import com.ctg.innovic.cmmpdi.dirsync.utils.LogUtils;
import com.unboundid.util.NotNull;
import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.ldap.AttributeInUseException;
import org.springframework.ldap.NameAlreadyBoundException;
import org.springframework.ldap.NameNotFoundException;
import org.springframework.ldap.UncategorizedLdapException;
import org.springframework.ldap.core.ContextMapper;
import org.springframework.ldap.core.ContextSource;
import org.springframework.ldap.core.DirContextAdapter;
import org.springframework.ldap.core.DirContextOperations;
import org.springframework.ldap.core.LdapTemplate;
import org.springframework.ldap.core.support.BaseLdapPathContextSource;
import org.springframework.ldap.pool2.factory.PooledContextSource;
import org.springframework.ldap.query.LdapQuery;
import org.springframework.ldap.query.LdapQueryBuilder;
import org.springframework.ldap.support.LdapNameBuilder;
import org.springframework.ldap.support.LdapUtils;
import org.springframework.stereotype.Service;

import javax.mail.internet.AddressException;
import javax.mail.internet.InternetAddress;
import javax.naming.InvalidNameException;
import javax.naming.Name;
import javax.naming.directory.BasicAttribute;
import javax.naming.directory.DirContext;
import javax.naming.directory.ModificationItem;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;

@Service
public class CMMPDILdapGroupService {

    private static final Logger logger = LogManager.getLogger(CMMPDILdapGroupService.class);

    private static final DateTimeFormatter LDAP_TIMESTAMP_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss.S'Z'").withZone(ZoneOffset.UTC);

    /** Delay after binding a new group object before adding members one by one (1 second). */
    public static final long DEFAULT_GROUP_CREATE_MEMBER_DELAY_MS = 1000L;

    private enum BindResult {
        CREATED,
        ALREADY_EXISTS_SKIPPED,
        FAILED
    }

    private final boolean executionDryrun;
    private final CMMPDILdapCacheService cmmpdiLdapCacheService;
    private final CMMPCacheService exchangeCacheService;
    private final LdapTemplate ldapTemplate;
    private final CMMPDILdapQueryService cmmpdiLdapQueryService;
    private final String cmmpdiBaseDn;
    private long groupCreateMemberDelayMs = DEFAULT_GROUP_CREATE_MEMBER_DELAY_MS;

    public CMMPDILdapGroupService(
            boolean executionDryrun,
            CMMPDILdapCacheService cmmpdiLdapCacheService,
            CMMPCacheService exchangeCacheService,
            LdapTemplate ldapTemplate,
            CMMPDILdapQueryService cmmpdiLdapQueryService) {
        this(executionDryrun, cmmpdiLdapCacheService, exchangeCacheService, ldapTemplate, cmmpdiLdapQueryService, "");
    }

    @Autowired
    public CMMPDILdapGroupService(
            @Value("${execution.dryrun:false}") boolean executionDryrun,
            CMMPDILdapCacheService cmmpdiLdapCacheService,
            CMMPCacheService exchangeCacheService,
            @Qualifier("cmmpdiLdapTemplate") LdapTemplate ldapTemplate,
            CMMPDILdapQueryService cmmpdiLdapQueryService,
            @Value("${cmmpdi.bdo.baseOU:}") String cmmpdiBaseDn) {
        this.executionDryrun = executionDryrun;
        this.cmmpdiLdapCacheService = cmmpdiLdapCacheService;
        this.exchangeCacheService = exchangeCacheService;
        this.ldapTemplate = ldapTemplate;
        this.cmmpdiLdapQueryService = cmmpdiLdapQueryService;
        this.cmmpdiBaseDn = StringUtils.trimToEmpty(cmmpdiBaseDn);
    }

    // -------------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------------

    public List<CMMPDILdapGroup> getAllGroupUnderParamOU(@NotNull String pOU) {
        logEntering();

        logger.info("Trying to fetch CMMP-DI directory groups under OU {}", pOU);

        LdapQuery query = LdapQueryBuilder.query()
                .base(pOU)
                .where(Constants.LdapField.OBJECT_CLASS).is("group");

        logger.debug("LDAP Base DN: {}, filter: {}", query.base(), query.filter());

        List<CMMPDILdapGroup> result;
        try {
            result = LdapPagingUtils.findAllPaged(ldapTemplate, query, CMMPDILdapGroup.class);
        } catch (NameNotFoundException e) {
            logger.warn("OU {} does not exist. Creating OU hierarchy.", LogUtils.sanitize(pOU));
            createOuHierarchyIfNotExists(pOU);
            result = Collections.emptyList();
        }

        logger.info("{} groups have been fetched from directory", String.format("%06d", result.size()));
        return result;
    }

    /**
     * Deletes a CMMP-DI BDO group that no longer exists in source Exchange LDAP:
     * respects {@code execution.dryrun=true}, backs up the entry before unbinding,
     * and evicts it from {@link CMMPDILdapCacheService}.
     */
    public boolean deleteCMMPDIBDOGroup(@NotNull CMMPDILdapGroup cmmpdiGroup) {
        logEntering();

        if (StringUtils.isBlank(cmmpdiGroup.getDn())) {
            logger.warn("Cannot delete BDO group with blank DN (email={})", LogUtils.sanitize(cmmpdiGroup.getEmail()));
            return false;
        }

        logger.info("Going to delete BDO group object smtp='{}', DN='{}', dryRun={}",
                LogUtils.sanitize(cmmpdiGroup.getEmail()),
                LogUtils.sanitize(cmmpdiGroup.getDn()),
                executionDryrun);

        if (executionDryrun) {
            logger.debug("[DryRun] Skipping BDO group deletion for DN='{}'", LogUtils.sanitize(cmmpdiGroup.getDn()));
            return true;
        }

        boolean deleted = cmmpdiLdapQueryService.deleteCMMPDIBDOObjectByGroup(cmmpdiGroup);
        if (deleted) {
            cmmpdiLdapCacheService.removeGroupCache(cmmpdiGroup);
        }
        return deleted;
    }

    public boolean createOrUpdateCMMPDIGroup(@NotNull CMMPExchangeLdapGroup exchangeGroup)
            throws InvalidNameException, DirSyncApplicationException {
        logEntering();

        String smtp = normalizeEmail(exchangeGroup.getMail());
        if (smtp.isEmpty()) {
            logger.warn("Skipping group with blank SMTP address, original DN = {}", exchangeGroup.getDn());
            return false;
        }

        CMMPDILdapUser collidingUser = this.cmmpdiLdapCacheService.getCMMPDIUserDnBySMTP(smtp);
        CMMPDILdapGroup existingGroup = this.cmmpdiLdapCacheService.getCMMPDIGroupDnBySMTP(smtp);

        // Remove colliding user if the SMTP address was previously assigned to a user object
        if (collidingUser != null) {
            logger.info("Detected SMTP address {} already used by user {}, removing colliding user object.",
                    LogUtils.sanitize(smtp), LogUtils.sanitize(collidingUser.getDn()));
            if (!deleteCollidingUser(collidingUser)) {
                logger.error("Failed to remove colliding user {} for SMTP {}; aborting group sync.",
                        LogUtils.sanitize(collidingUser.getDn()), LogUtils.sanitize(smtp));
                return false;
            }
        }

        if (existingGroup == null) {
            logger.info("Going to create group {} with SMTP address {}",
                    LogUtils.sanitize(exchangeGroup.getDn()), LogUtils.sanitize(smtp));
            return this.createCMMPDIGroup(exchangeGroup);
        }

        logger.debug("Cache hit for group smtp='{}' at DN='{}'; updating attributes and membership",
                LogUtils.sanitize(smtp), LogUtils.sanitize(existingGroup.getDn()));
        // Normal update path for existing group
        boolean attrsUpdated = this.updateGroupAttributes(exchangeGroup, existingGroup);
        boolean membersUpdated = this.updateGroupMembership(exchangeGroup, existingGroup);
        logger.debug("Group update result for smtp='{}': attrsUpdated={}, membersUpdated={}",
                LogUtils.sanitize(smtp), attrsUpdated, membersUpdated);
        return attrsUpdated && membersUpdated;
    }

    public List<Name> getMemberListBasedOnCMMPOfDI(@NotNull CMMPExchangeLdapGroup exchangeGroup)
            throws DirSyncApplicationException {
        logEntering();
        return new ArrayList<>(resolveMemberRealDns(exchangeGroup));
    }

    public boolean createWGDCMMPDIGroup(@NotNull CMMPDILdapGroup cmmpdiGroup) {
        logEntering();

        String smtp = normalizeEmail(cmmpdiGroup.getEmail());
        String localPart = getLocalPart(smtp);
        if (localPart == null) {
            logger.error("Cannot create WGD group: invalid or missing email '{}'", cmmpdiGroup.getEmail());
            return false;
        }

        String cn = "wgd_" + localPart;
        Name dn = LdapNameBuilder.newInstance()
                .add("OU", "CMMPDI-BDOs")
                .add("OU", "WGD")
                .add("OU", "Group")
                .add("cn", cn)
                .build();

        logger.debug("Generate WGD Group DN = {}", dn);

        DirContextAdapter context = new DirContextAdapter(dn);
        context.setUpdateMode(false);
        context.setAttributeValues(Constants.LdapField.OBJECT_CLASS, new String[]{
                "top", "posixGroup", "group"
        });
        context.setAttributeValues(Constants.LdapField.OU_PATH, new String[]{
                "/",
                "/CMMPDI-BDOs",
                "/CMMPDI-BDOs/WGD",
                "/CMMPDI-BDOs/WGD/Group"
        });

        String now = LDAP_TIMESTAMP_FORMAT.format(Instant.now());
        context.setAttributeValue(Constants.LdapField.MAIL, smtp);
        context.setAttributeValue(Constants.LdapField.CN, cn);
        context.setAttributeValue(Constants.LdapField.DISTINGUISHED_NAME, dn.toString());
        setAttributeIfNotBlank(context, Constants.LdapField.DISPLAY_NAME, cmmpdiGroup.getDisplayName());
        context.setAttributeValue(Constants.LdapField.WHEN_CREATED, now);
        context.setAttributeValue(Constants.LdapField.WHEN_CHANGED, now);
        setAttributeIfNotBlank(context, Constants.LdapField.EXTENSION_ATTRIBUTE_7, cmmpdiGroup.getExtensionAttribute7());
        setAttributeIfNotBlank(context, Constants.LdapField.HIDE_FROM_ADDRESS_LISTS,
                toCleanString(cmmpdiGroup.getHideFromAddressLists()));
        setAttributeIfNotBlank(context, Constants.LdapField.PROXY_ADDRESSES,
                normalizeProxyAddresses(cmmpdiGroup.getProxyAddresses()));

        Set<String> uniqueMembers = new LinkedHashSet<>();
        Collection<Name> members = cmmpdiGroup.getMembers();
        if (members != null && !members.isEmpty()) {
            for (Name member : members) {
                if (member != null && StringUtils.isNotBlank(member.toString())) {
                    uniqueMembers.add(member.toString().trim());
                }
            }
        }

        logger.debug("Prepared WGD Group DN='{}' (without members initially), memberCount={}, dryRun={}",
                LogUtils.sanitize(dn), uniqueMembers.size(), executionDryrun);

        if (executionDryrun) {
            logger.debug("[DryRun] Skipping LDAP bind for WGD Group DN='{}' (would sleep {}ms and add {} member(s) one by one)",
                    LogUtils.sanitize(dn), groupCreateMemberDelayMs, uniqueMembers.size());
            return true;
        }

        BindResult bindResult = bindNewGroupEntry(context);
        if (bindResult == BindResult.FAILED) {
            return false;
        }
        if (bindResult == BindResult.CREATED && !uniqueMembers.isEmpty()) {
            sleepAfterGroupCreate(dn);
            return addMembersOneByOne(dn, uniqueMembers);
        }
        return true;
    }

    /**
     * Deletes a WGD group that is no longer eligible in BDO, respecting {@code execution.dryrun}
     * and backing up the entry before unbinding.
     */
    public boolean deleteWGDGroupByDN(@NotNull CMMPDILdapGroup wgdGroup) {
        logEntering();

        if (StringUtils.isBlank(wgdGroup.getDn())) {
            logger.warn("Cannot delete WGD group with blank DN (email={})", LogUtils.sanitize(wgdGroup.getEmail()));
            return false;
        }

        logger.info("Going to delete WGD group smtp='{}', DN='{}', dryRun={}",
                LogUtils.sanitize(wgdGroup.getEmail()),
                LogUtils.sanitize(wgdGroup.getDn()),
                executionDryrun);

        if (executionDryrun) {
            logger.debug("[DryRun] Skipping WGD group deletion for DN='{}'", LogUtils.sanitize(wgdGroup.getDn()));
            return true;
        }

        return cmmpdiLdapQueryService.deleteCMMPDIBDOObjectByGroup(wgdGroup);
    }

    public boolean createCMMPDIGroup(@NotNull CMMPExchangeLdapGroup exchangeGroup)
            throws InvalidNameException, DirSyncApplicationException {
        logEntering();

        String smtp = normalizeEmail(exchangeGroup.getMail());
        String cn = getLocalPart(smtp);
        if (cn == null) {
            logger.error("Cannot upsert BDO group: invalid or missing email '{}'", exchangeGroup.getMail());
            return false;
        }

        LdapNameBuilder builder = LdapNameBuilder.newInstance(Constants.LdapOu.BDO);
        String[] ous = extractOus(Objects.toString(exchangeGroup.getDn(), ""));
        for (int i = ous.length - 2; i >= 0; i--) {
            builder.add("ou", ous[i]);
        }
        Name targetDn = builder.add("cn", cn).build();

        // 1. Check LDAP directly (target DN first, then cross-OU fallback by mail/cn)
        logger.debug("createCMMPDIGroup: resolved targetDn='{}' (smtp='{}', cn='{}', sourceOus={})",
                LogUtils.sanitize(targetDn), LogUtils.sanitize(smtp), LogUtils.sanitize(cn), Arrays.toString(ous));
        DirContextOperations existing = findExistingGroupContext(targetDn, smtp, cn);
        if (existing != null) {
            logger.debug("createCMMPDIGroup: found existing LDAP group at DN='{}' (targetDn='{}'); switching to updateExistingGroupContext",
                    LogUtils.sanitize(existing.getDn()), LogUtils.sanitize(targetDn));
            return updateExistingGroupContext(exchangeGroup, existing);
        }

        // 2. Group does not exist — build new entry context WITHOUT member attributes first
        DirContextAdapter context = buildBdoGroupContext(exchangeGroup, targetDn, smtp, cn);
        List<String> translatedMembers = this.convertMembershipListFromCMMP(exchangeGroup);
        logger.debug("Binding new BDO Group DN='{}' (without members initially), memberCount={}, dryRun={}",
                LogUtils.sanitize(targetDn), translatedMembers.size(), executionDryrun);

        if (executionDryrun) {
            logger.debug("[DryRun] Skipping LDAP bind for BDO Group DN='{}' (would sleep {}ms and add {} member(s) one by one)",
                    LogUtils.sanitize(targetDn), groupCreateMemberDelayMs, translatedMembers.size());
            return true;
        }

        long bindStartMs = System.currentTimeMillis();
        boolean bound = false;
        try {
            ldapTemplate.bind(context);
            bound = true;
            logger.debug("Successfully bound new BDO Group DN='{}' in {} ms",
                    LogUtils.sanitize(targetDn), System.currentTimeMillis() - bindStartMs);
        } catch (NameNotFoundException missingParent) {
            logger.warn("Parent OU missing for '{}'; creating OU hierarchy and retrying bind.", LogUtils.sanitize(targetDn));
            try {
                createParentOuHierarchyIfNotExists(targetDn);
                ldapTemplate.bind(context);
                bound = true;
                logger.debug("Successfully bound new BDO Group DN='{}' after OU creation in {} ms",
                        LogUtils.sanitize(targetDn), System.currentTimeMillis() - bindStartMs);
            } catch (NameAlreadyBoundException e) {
                logger.debug("Bind collision (NameAlreadyBoundException) after OU creation for '{}'; retrying update",
                        LogUtils.sanitize(targetDn));
                return retryUpdateAfterCollision(exchangeGroup, targetDn, smtp, cn);
            } catch (UncategorizedLdapException e) {
                if (isAlreadyExistsError(e)) {
                    logger.debug("Bind collision (already exists) after OU creation for '{}'; retrying update",
                            LogUtils.sanitize(targetDn));
                    return retryUpdateAfterCollision(exchangeGroup, targetDn, smtp, cn);
                }
                logger.error("Failed to bind group '{}' after OU creation: {}", LogUtils.sanitize(targetDn), e.getMessage(), e);
                return false;
            } catch (Exception retryEx) {
                logger.error("Failed to bind group '{}' after OU creation: {}", LogUtils.sanitize(targetDn), retryEx.getMessage(), retryEx);
                return false;
            }
        } catch (NameAlreadyBoundException e) {
            // Race condition or server-side uniqueness collision
            logger.debug("Bind collision (NameAlreadyBoundException) for '{}'; retrying update",
                    LogUtils.sanitize(targetDn));
            return retryUpdateAfterCollision(exchangeGroup, targetDn, smtp, cn);
        } catch (UncategorizedLdapException e) {
            if (isAlreadyExistsError(e)) {
                logger.debug("Bind collision (already exists) for '{}'; retrying update",
                        LogUtils.sanitize(targetDn));
                return retryUpdateAfterCollision(exchangeGroup, targetDn, smtp, cn);
            }
            logger.error("Failed to bind group '{}' (UncategorizedLdapException): {}", LogUtils.sanitize(targetDn), e.getMessage(), e);
            return false;
        } catch (Exception e) {
            logger.error("Failed to bind group '{}': {}", LogUtils.sanitize(targetDn), e.getMessage(), e);
            return false;
        }

        if (!bound) {
            return false;
        }

        // 3. Sleep 3 seconds after group creation so ApacheDS finishes indexing the entry,
        //    then add members one at a time and refresh the BDO group cache.
        boolean membersOk = true;
        if (!translatedMembers.isEmpty()) {
            sleepAfterGroupCreate(targetDn);
            membersOk = addMembersOneByOne(targetDn, translatedMembers);
        } else {
            logger.debug("Group '{}' has 0 translated members; skipping post-create sleep and member add",
                    LogUtils.sanitize(targetDn));
        }

        cmmpdiLdapCacheService.addGroupCache(smtp);
        if (cmmpdiLdapCacheService.getCMMPDIGroupDnBySMTP(smtp) == null) {
            logger.debug("Post-create LDAP lookup for group smtp='{}' returned 0 records; registering fallback cache entry DN='{}'",
                    LogUtils.sanitize(smtp), LogUtils.sanitize(targetDn));
            CMMPDILdapGroup fallbackGroup = new CMMPDILdapGroup();
            fallbackGroup.setDn(LdapUtils.newLdapName(targetDn));
            fallbackGroup.setEmail(smtp);
            cmmpdiLdapCacheService.addGroupCache(fallbackGroup);
        }
        logger.debug("Completed createCMMPDIGroup for smtp='{}', targetDn='{}', membersOk={}, totalElapsedMs={}",
                LogUtils.sanitize(smtp), LogUtils.sanitize(targetDn), membersOk, System.currentTimeMillis() - bindStartMs);
        return membersOk;
    }

    private DirContextAdapter buildBdoGroupContext(
            CMMPExchangeLdapGroup exchangeGroup,
            Name dn,
            String smtp,
            String cn) {

        DirContextAdapter context = new DirContextAdapter(dn);
        context.setUpdateMode(false);
        context.setAttributeValues(Constants.LdapField.OBJECT_CLASS, new String[]{
                "top", "posixGroup", "group"
        });
        context.setAttributeValues(Constants.LdapField.OU_PATH, buildOuPaths(dn));

        String now = LDAP_TIMESTAMP_FORMAT.format(Instant.now());
        context.setAttributeValue(Constants.LdapField.MAIL, smtp);
        context.setAttributeValue(Constants.LdapField.CN, cn);
        context.setAttributeValue(Constants.LdapField.DISTINGUISHED_NAME, dn.toString());
        setAttributeIfNotBlank(context, Constants.LdapField.DISPLAY_NAME, exchangeGroup.getDisplayName());
        context.setAttributeValue(Constants.LdapField.WHEN_CREATED, now);
        context.setAttributeValue(Constants.LdapField.WHEN_CHANGED, now);
        setAttributeIfNotBlank(context, Constants.LdapField.EXTENSION_ATTRIBUTE_7, exchangeGroup.getExtensionAttribute7());
        setAttributeIfNotBlank(context, Constants.LdapField.HIDE_FROM_ADDRESS_LISTS,
                toCleanString(exchangeGroup.getMsExchHideFromAddressLists()));
        setAttributeIfNotBlank(context, Constants.LdapField.PROXY_ADDRESSES,
                normalizeProxyAddresses(exchangeGroup.getProxyAddresses()));

        // Members are intentionally NOT set during initial bind; they are added one by one after a 3-second delay.
        return context;
    }

    private DirContextOperations findExistingGroupContext(Name targetDn, String smtp, String cn) {
        try {
            DirContextOperations atTargetDn = ldapTemplate.lookupContext(targetDn);
            String existingMail = normalizeEmail(atTargetDn.getStringAttribute(Constants.LdapField.MAIL));
            if (smtp.equals(existingMail)) {
                return atTargetDn;
            }
            logger.debug("findExistingGroupContext: entry at '{}' has different mail='{}' (expected '{}'); treating as CN collision",
                    LogUtils.sanitize(targetDn), LogUtils.sanitize(existingMail), LogUtils.sanitize(smtp));
        } catch (NameNotFoundException notAtTargetDn) {
            // Fall through to search by mail across BDO OUs
        }

        LdapQuery query = LdapQueryBuilder.query()
                .base(Constants.LdapOu.BDO)
                .where(Constants.LdapField.OBJECT_CLASS).is("group")
                .and(Constants.LdapField.MAIL).is(smtp);

        List<DirContextOperations> matches = ldapTemplate.search(
                query,
                (ContextMapper<DirContextOperations>) ctx -> (DirContextOperations) ctx
        );
        if (matches.isEmpty()) {
            return null;
        }
        Name existingDn = matches.get(0).getDn();
        logger.warn("Group (mail='{}') already exists at '{}' instead of '{}'; updating existing entry.",
                LogUtils.sanitize(smtp), LogUtils.sanitize(existingDn), LogUtils.sanitize(targetDn));
        return ldapTemplate.lookupContext(existingDn);
    }

    private boolean retryUpdateAfterCollision(
            CMMPExchangeLdapGroup exchangeGroup,
            Name targetDn,
            String smtp,
            String cn) throws DirSyncApplicationException {

        DirContextOperations existing = findExistingGroupContext(targetDn, smtp, cn);
        if (existing != null) {
            return updateExistingGroupContext(exchangeGroup, existing);
        }

        // No group with the same mail exists — CN collision with a different entry; retry with "_" + 4 random digits
        LdapName origDn = LdapUtils.newLdapName(targetDn);
        LdapName parentDn = origDn.size() > 1
                ? new LdapName(origDn.getRdns().subList(0, origDn.size() - 1))
                : LdapUtils.emptyLdapName();
        List<String> translatedMembers = this.convertMembershipListFromCMMP(exchangeGroup);

        final int maxSuffixAttempts = 3;
        for (int attempt = 1; attempt <= maxSuffixAttempts; attempt++) {
            String suffixedCn = cn + "_" + String.format("%04d", ThreadLocalRandom.current().nextInt(10000));
            Name suffixedDn = LdapNameBuilder.newInstance(parentDn).add("cn", suffixedCn).build();
            DirContextAdapter retryContext = buildBdoGroupContext(exchangeGroup, suffixedDn, smtp, suffixedCn);

            logger.warn("CN collision for group mail='{}' at DN='{}'; retrying bind [{}/{}] with suffixed CN '{}' (new DN='{}')",
                    LogUtils.sanitize(smtp), LogUtils.sanitize(targetDn), attempt, maxSuffixAttempts,
                    LogUtils.sanitize(suffixedCn), LogUtils.sanitize(suffixedDn));
            try {
                ldapTemplate.bind(retryContext);
                boolean membersOk = true;
                if (!translatedMembers.isEmpty()) {
                    sleepAfterGroupCreate(suffixedDn);
                    membersOk = addMembersOneByOne(suffixedDn, translatedMembers);
                }
                cmmpdiLdapCacheService.addGroupCache(smtp);
                if (cmmpdiLdapCacheService.getCMMPDIGroupDnBySMTP(smtp) == null) {
                    CMMPDILdapGroup fallbackGroup = new CMMPDILdapGroup();
                    fallbackGroup.setDn(LdapUtils.newLdapName(suffixedDn));
                    fallbackGroup.setEmail(smtp);
                    cmmpdiLdapCacheService.addGroupCache(fallbackGroup);
                }
                return membersOk;
            } catch (NameAlreadyBoundException retryCollision) {
                logger.debug("Suffixed group CN '{}' also collided (attempt {}/{})",
                        LogUtils.sanitize(suffixedCn), attempt, maxSuffixAttempts);
            } catch (UncategorizedLdapException retryUncat) {
                if (isAlreadyExistsError(retryUncat)) {
                    logger.debug("Suffixed group CN '{}' also collided (attempt {}/{})",
                            LogUtils.sanitize(suffixedCn), attempt, maxSuffixAttempts);
                } else {
                    logger.error("Failed to bind group '{}' with suffixed CN '{}': {}",
                            LogUtils.sanitize(smtp), LogUtils.sanitize(suffixedCn), retryUncat.getMessage(), retryUncat);
                    return false;
                }
            } catch (Exception e) {
                logger.error("Failed to bind group '{}' with suffixed CN '{}': {}",
                        LogUtils.sanitize(smtp), LogUtils.sanitize(suffixedCn), e.getMessage(), e);
                return false;
            }
        }

        logger.error("Exhausted {} suffixed-CN retry attempts for group mail='{}' (original DN='{}').",
                maxSuffixAttempts, LogUtils.sanitize(smtp), LogUtils.sanitize(targetDn));
        return false;
    }

    private boolean updateExistingGroupContext(
            CMMPExchangeLdapGroup exchangeGroup,
            DirContextOperations existing) throws DirSyncApplicationException {

        Name existingDn = existing.getDn();
        List<ModificationItem> mods = new ArrayList<>();

        // 1. Diff scalar attributes
        addDiffIfChanged(mods, Constants.LdapField.MAIL,
                normalizeEmail(exchangeGroup.getMail()),
                normalizeEmail(existing.getStringAttribute(Constants.LdapField.MAIL)));

        addDiffIfChanged(mods, Constants.LdapField.DISPLAY_NAME,
                toCleanString(exchangeGroup.getDisplayName()),
                toCleanString(existing.getStringAttribute(Constants.LdapField.DISPLAY_NAME)));

        addDiffIfChanged(mods, Constants.LdapField.EXTENSION_ATTRIBUTE_7,
                toCleanString(exchangeGroup.getExtensionAttribute7()),
                toCleanString(existing.getStringAttribute(Constants.LdapField.EXTENSION_ATTRIBUTE_7)));

        addDiffIfChanged(mods, Constants.LdapField.HIDE_FROM_ADDRESS_LISTS,
                toCleanString(exchangeGroup.getMsExchHideFromAddressLists()),
                toCleanString(existing.getStringAttribute(Constants.LdapField.HIDE_FROM_ADDRESS_LISTS)));

        addDiffIfChanged(mods, Constants.LdapField.PROXY_ADDRESSES,
                normalizeProxyAddresses(exchangeGroup.getProxyAddresses()),
                normalizeProxyAddresses(existing.getStringAttribute(Constants.LdapField.PROXY_ADDRESSES)));

        // 2. Diff group members (case-insensitive DN comparison)
        Map<String, String> existingMembersByKey = new LinkedHashMap<>();
        String[] currentMemberAttrs = existing.getStringAttributes(Constants.LdapField.MEMBER);
        if (currentMemberAttrs != null) {
            for (String memberDn : currentMemberAttrs) {
                if (StringUtils.isNotBlank(memberDn)) {
                    String trimmed = memberDn.trim();
                    existingMembersByKey.putIfAbsent(canonicalDnKey(trimmed), trimmed);
                }
            }
        }

        Map<String, String> targetMembersByKey = new LinkedHashMap<>();
        for (String translatedDn : this.convertMembershipListFromCMMP(exchangeGroup)) {
            if (StringUtils.isNotBlank(translatedDn)) {
                String trimmed = translatedDn.trim();
                targetMembersByKey.putIfAbsent(canonicalDnKey(trimmed), trimmed);
            }
        }

        List<String> toAdd = new ArrayList<>();
        for (Map.Entry<String, String> entry : targetMembersByKey.entrySet()) {
            if (!existingMembersByKey.containsKey(entry.getKey())) {
                toAdd.add(entry.getValue());
            }
        }

        List<String> toRemove = new ArrayList<>();
        for (Map.Entry<String, String> entry : existingMembersByKey.entrySet()) {
            if (!targetMembersByKey.containsKey(entry.getKey())) {
                toRemove.add(entry.getValue());
            }
        }

        boolean membershipChanged = !toAdd.isEmpty() || !toRemove.isEmpty();

        if (mods.isEmpty() && !membershipChanged) {
            logger.debug("No changes detected during group upsert for '{}'", LogUtils.sanitize(existingDn));
            return true;
        }

        boolean attrsOk = true;
        if (!mods.isEmpty()) {
            mods.add(new ModificationItem(DirContext.REPLACE_ATTRIBUTE,
                    new BasicAttribute(Constants.LdapField.WHEN_CHANGED, LDAP_TIMESTAMP_FORMAT.format(Instant.now()))));

            mods.forEach(mod -> logger.info("{} {}", LogUtils.sanitize(existingDn), mod));

            if (!executionDryrun) {
                try {
                    ldapTemplate.modifyAttributes(existingDn, mods.toArray(new ModificationItem[0]));
                } catch (Exception e) {
                    logger.error("Failed to update group attributes for '{}': {}", LogUtils.sanitize(existingDn), e.getMessage(), e);
                    attrsOk = false;
                }
            }
        }

        boolean membersOk = true;
        if (membershipChanged) {
            logger.info("Membership changed during group upsert for '{}': +{} added, -{} removed (existing={}, target={})",
                    LogUtils.sanitize(existingDn), toAdd.size(), toRemove.size(),
                    existingMembersByKey.size(), targetMembersByKey.size());
            membersOk = replaceMembersByRemoveAllAndAddOneByOne(existingDn, targetMembersByKey.values(), mods.isEmpty());
        }

        return attrsOk && membersOk;
    }
    // -------------------------------------------------------------------------
    // Update & Membership Sync Workflows
    // -------------------------------------------------------------------------

    private boolean updateGroupAttributes(
            @NotNull CMMPExchangeLdapGroup exchangeGroup,
            @NotNull CMMPDILdapGroup cmmpdiGroup) {
        logEntering();

        Name dn = resolveGroupDn(cmmpdiGroup);
        if (dn == null) {
            logger.error("Cannot update group attributes: missing DN for email '{}'", cmmpdiGroup.getEmail());
            return false;
        }

        logger.debug("Checking group attributes for '{}'", dn);

        List<ModificationItem> mods = new ArrayList<>();

        addDiffIfChanged(mods, Constants.LdapField.DISPLAY_NAME,
                toCleanString(exchangeGroup.getDisplayName()),
                toCleanString(cmmpdiGroup.getDisplayName()));

        addDiffIfChanged(mods, Constants.LdapField.EXTENSION_ATTRIBUTE_7,
                toCleanString(exchangeGroup.getExtensionAttribute7()),
                toCleanString(cmmpdiGroup.getExtensionAttribute7()));

        addDiffIfChanged(mods, Constants.LdapField.HIDE_FROM_ADDRESS_LISTS,
                toCleanString(exchangeGroup.getMsExchHideFromAddressLists()),
                toCleanString(cmmpdiGroup.getHideFromAddressLists()));

        addDiffIfChanged(mods, Constants.LdapField.PROXY_ADDRESSES,
                normalizeProxyAddresses(exchangeGroup.getProxyAddresses()),
                normalizeProxyAddresses(cmmpdiGroup.getProxyAddresses()));

        if (mods.isEmpty()) {
            logger.debug("No attribute difference detected for group '{}'", dn);
            return true;
        }

        mods.add(new ModificationItem(DirContext.REPLACE_ATTRIBUTE,
                new BasicAttribute(Constants.LdapField.WHEN_CHANGED, LDAP_TIMESTAMP_FORMAT.format(Instant.now()))));

        mods.forEach(mod -> logger.info("{} {}", dn, mod));

        if (executionDryrun) {
            return true;
        }

        try {
            ldapTemplate.modifyAttributes(dn, mods.toArray(new ModificationItem[0]));
            return true;
        } catch (Exception e) {
            logger.error("Failed to update group attributes for '{}': {}", dn, e.getMessage(), e);
            return false;
        }
    }

    public boolean updateWGDCMMPDIGroup(@NotNull CMMPDILdapGroup bdoGroup) {
        logEntering();

        String smtp = normalizeEmail(bdoGroup.getEmail());
        String localPart = getLocalPart(smtp);
        if (localPart == null) {
            logger.error("Cannot update WGD group: invalid or missing email '{}'", bdoGroup.getEmail());
            return false;
        }

        String cn = "wgd_" + localPart;
        Name dn = LdapNameBuilder.newInstance()
                .add("OU", "CMMPDI-BDOs")
                .add("OU", "WGD")
                .add("OU", "Group")
                .add("cn", cn)
                .build();

        DirContextOperations existing;
        try {
            existing = ldapTemplate.lookupContext(dn);
        } catch (NameNotFoundException e) {
            logger.warn("WGD group '{}' not found during update; creating it instead.", dn);
            return createWGDCMMPDIGroup(bdoGroup);
        } catch (Exception e) {
            logger.error("Failed to lookup WGD group '{}': {}", dn, e.getMessage(), e);
            return false;
        }

        List<ModificationItem> mods = new ArrayList<>();

        // 1. Diff scalar attributes matching createWGDCMMPDIGroup
        addDiffIfChanged(mods, Constants.LdapField.MAIL,
                smtp,
                normalizeEmail(existing.getStringAttribute(Constants.LdapField.MAIL)));

        addDiffIfChanged(mods, Constants.LdapField.DISPLAY_NAME,
                toCleanString(bdoGroup.getDisplayName()),
                toCleanString(existing.getStringAttribute(Constants.LdapField.DISPLAY_NAME)));

        addDiffIfChanged(mods, Constants.LdapField.EXTENSION_ATTRIBUTE_7,
                toCleanString(bdoGroup.getExtensionAttribute7()),
                toCleanString(existing.getStringAttribute(Constants.LdapField.EXTENSION_ATTRIBUTE_7)));

        addDiffIfChanged(mods, Constants.LdapField.HIDE_FROM_ADDRESS_LISTS,
                toCleanString(bdoGroup.getHideFromAddressLists()),
                toCleanString(existing.getStringAttribute(Constants.LdapField.HIDE_FROM_ADDRESS_LISTS)));

        addDiffIfChanged(mods, Constants.LdapField.PROXY_ADDRESSES,
                normalizeProxyAddresses(bdoGroup.getProxyAddresses()),
                normalizeProxyAddresses(existing.getStringAttribute(Constants.LdapField.PROXY_ADDRESSES)));

        // 2. Diff group membership (case-insensitive DN comparison)
        Map<String, String> existingMembersByKey = new LinkedHashMap<>();
        String[] currentMemberAttrs = existing.getStringAttributes(Constants.LdapField.MEMBER);
        if (currentMemberAttrs != null) {
            for (String memberDn : currentMemberAttrs) {
                if (StringUtils.isNotBlank(memberDn)) {
                    String trimmed = memberDn.trim();
                    existingMembersByKey.putIfAbsent(canonicalDnKey(trimmed), trimmed);
                }
            }
        }

        Map<String, String> targetMembersByKey = new LinkedHashMap<>();
        Collection<Name> bdoMembers = bdoGroup.getMembers();
        if (bdoMembers != null) {
            for (Name member : bdoMembers) {
                if (member != null && StringUtils.isNotBlank(member.toString())) {
                    String qualified = toFullMemberDn(member.toString().trim());
                    targetMembersByKey.putIfAbsent(canonicalDnKey(qualified), qualified);
                }
            }
        }

        List<String> toAdd = new ArrayList<>();
        for (Map.Entry<String, String> entry : targetMembersByKey.entrySet()) {
            if (!existingMembersByKey.containsKey(entry.getKey())) {
                toAdd.add(entry.getValue());
            }
        }

        List<String> toRemove = new ArrayList<>();
        for (Map.Entry<String, String> entry : existingMembersByKey.entrySet()) {
            if (!targetMembersByKey.containsKey(entry.getKey())) {
                toRemove.add(entry.getValue());
            }
        }

        boolean membershipChanged = !toAdd.isEmpty() || !toRemove.isEmpty();

        if (mods.isEmpty() && !membershipChanged) {
            logger.debug("No difference detected for WGD group '{}'", LogUtils.sanitize(dn));
            return true;
        }

        boolean attrsOk = true;
        if (!mods.isEmpty()) {
            mods.add(new ModificationItem(DirContext.REPLACE_ATTRIBUTE,
                    new BasicAttribute(Constants.LdapField.WHEN_CHANGED, LDAP_TIMESTAMP_FORMAT.format(Instant.now()))));

            mods.forEach(mod -> logger.info("{} {}", LogUtils.sanitize(dn), mod));

            if (!executionDryrun) {
                try {
                    ldapTemplate.modifyAttributes(dn, mods.toArray(new ModificationItem[0]));
                } catch (Exception e) {
                    logger.error("Failed to update WGD group attributes for '{}': {}", LogUtils.sanitize(dn), e.getMessage(), e);
                    attrsOk = false;
                }
            }
        }

        boolean membersOk = true;
        if (membershipChanged) {
            logger.info("Membership changed for WGD group '{}': +{} added, -{} removed (existing={}, target={})",
                    LogUtils.sanitize(dn), toAdd.size(), toRemove.size(),
                    existingMembersByKey.size(), targetMembersByKey.size());
            membersOk = replaceMembersByRemoveAllAndAddOneByOne(dn, targetMembersByKey.values(), mods.isEmpty());
        }

        return attrsOk && membersOk;
    }

    private boolean updateGroupMembership(
            @NotNull CMMPExchangeLdapGroup exchangeGroup,
            @NotNull CMMPDILdapGroup cmmpdiGroup) throws DirSyncApplicationException {
        logEntering();

        Name groupDn = resolveGroupDn(cmmpdiGroup);
        if (groupDn == null) {
            logger.error("Cannot update group membership: missing DN for email '{}'", LogUtils.sanitize(cmmpdiGroup.getEmail()));
            return false;
        }

        // Map canonical lowercase DN -> original DN string for case-insensitive set diffing
        Map<String, String> existingByKey = new LinkedHashMap<>();
        Collection<Name> currentMembers = cmmpdiGroup.getMembers();
        if (currentMembers != null) {
            for (Name member : currentMembers) {
                if (member != null && StringUtils.isNotBlank(member.toString())) {
                    String dnStr = member.toString().trim();
                    existingByKey.putIfAbsent(canonicalDnKey(dnStr), dnStr);
                }
            }
        }

        Map<String, String> targetByKey = new LinkedHashMap<>();
        for (String translatedDn : this.convertMembershipListFromCMMP(exchangeGroup)) {
            if (StringUtils.isNotBlank(translatedDn)) {
                String dnStr = translatedDn.trim();
                targetByKey.putIfAbsent(canonicalDnKey(dnStr), dnStr);
            }
        }

        List<String> toAdd = new ArrayList<>();
        for (Map.Entry<String, String> entry : targetByKey.entrySet()) {
            if (!existingByKey.containsKey(entry.getKey())) {
                toAdd.add(entry.getValue());
            }
        }

        List<String> toRemove = new ArrayList<>();
        for (Map.Entry<String, String> entry : existingByKey.entrySet()) {
            if (!targetByKey.containsKey(entry.getKey())) {
                toRemove.add(entry.getValue());
            }
        }

        if (toAdd.isEmpty() && toRemove.isEmpty()) {
            logger.debug("No membership changes for group '{}' ({} members)", LogUtils.sanitize(groupDn), existingByKey.size());
            return true;
        }

        logger.info("Updating membership for group '{}': +{} added, -{} removed (existing={}, target={})",
                LogUtils.sanitize(groupDn), toAdd.size(), toRemove.size(), existingByKey.size(), targetByKey.size());

        return replaceMembersByRemoveAllAndAddOneByOne(groupDn, targetByKey.values(), true);
    }

    // -------------------------------------------------------------------------
    // Group Member Persistence Helpers (Create Delay + Remove-All / Add-One-By-One)
    // -------------------------------------------------------------------------

    /**
     * Allows tests to adjust the post-create sleep duration (default is 1000 ms).
     */
    public void setGroupCreateMemberDelayMs(long groupCreateMemberDelayMs) {
        this.groupCreateMemberDelayMs = Math.max(0L, groupCreateMemberDelayMs);
    }

    /**
     * Waits after binding a new group entry and polls {@link LdapTemplate#lookupContext(Name)}
     * until the newly bound group is visible in ApacheDS / {@code DkPartition} before adding members.
     */
    protected void sleepAfterGroupCreate(Name groupDn) {
        if (executionDryrun) {
            return;
        }
        if (groupCreateMemberDelayMs > 0L) {
            logger.debug("Sleeping {} ms after creating group '{}' before readiness check and member adds",
                    groupCreateMemberDelayMs, LogUtils.sanitize(groupDn));
            try {
                Thread.sleep(groupCreateMemberDelayMs);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                logger.warn("Interrupted while waiting after creating group '{}'", LogUtils.sanitize(groupDn));
                return;
            }
        }
        waitUntilGroupReady(groupDn, 4, 2000L);
    }

    /**
     * Verifies that {@code groupDn} is readable via {@code lookupContext} (retrying with backoff
     * when {@code DkPartition} experiences brief write-visibility lag).
     */
    public boolean waitUntilGroupReady(Name groupDn, int maxAttempts, long retryDelayMs) {
        int attempts = Math.max(1, maxAttempts);
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                ldapTemplate.lookupContext(groupDn);
                logger.debug("Group '{}' confirmed visible in LDAP on readiness check [{}/{}]",
                        LogUtils.sanitize(groupDn), attempt, attempts);
                return true;
            } catch (NameNotFoundException notYetVisible) {
                if (attempt < attempts) {
                    logger.debug("Group '{}' not yet visible in LDAP on readiness check [{}/{}]; retrying in {} ms",
                            LogUtils.sanitize(groupDn), attempt, attempts, retryDelayMs);
                    if (retryDelayMs > 0L) {
                        try {
                            Thread.sleep(retryDelayMs);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            logger.warn("Interrupted during group readiness wait for '{}'", LogUtils.sanitize(groupDn));
                            return false;
                        }
                    }
                } else {
                    logger.warn("Group '{}' still not visible in LDAP after {}/{} readiness checks (NO_SUCH_OBJECT)",
                            LogUtils.sanitize(groupDn), attempt, attempts);
                }
            } catch (Exception e) {
                logger.debug("Group readiness check [{}/{}] for '{}' threw {}: {}",
                        attempt, attempts, LogUtils.sanitize(groupDn), e.getClass().getSimpleName(), e.getMessage());
                return false;
            }
        }
        return false;
    }

    /**
     * Replaces all members of an existing group by removing all current {@code member} values first,
     * then adding each target member DN back one at a time.
     */
    private boolean replaceMembersByRemoveAllAndAddOneByOne(
            Name groupDn,
            Collection<String> targetMembers,
            boolean updateWhenChanged) {

        Set<String> uniqueTargets = new LinkedHashSet<>();
        if (targetMembers != null) {
            for (String memberDn : targetMembers) {
                if (StringUtils.isNotBlank(memberDn)) {
                    uniqueTargets.add(memberDn.trim());
                }
            }
        }

        logger.info("Replacing members for group '{}': removing all existing members, then adding {} member(s) one by one (dryRun={})",
                LogUtils.sanitize(groupDn), uniqueTargets.size(), executionDryrun);

        if (executionDryrun) {
            logger.debug("[DryRun] Would remove all members and add {} member(s) one by one for group '{}'",
                    uniqueTargets.size(), LogUtils.sanitize(groupDn));
            return true;
        }

        if (!removeAllMembers(groupDn)) {
            return false;
        }

        boolean allAdded = addMembersOneByOne(groupDn, uniqueTargets);

        if (updateWhenChanged) {
            try {
                ModificationItem whenChangedMod = new ModificationItem(
                        DirContext.REPLACE_ATTRIBUTE,
                        new BasicAttribute(Constants.LdapField.WHEN_CHANGED, LDAP_TIMESTAMP_FORMAT.format(Instant.now()))
                );
                ldapTemplate.modifyAttributes(groupDn, new ModificationItem[]{whenChangedMod});
            } catch (Exception e) {
                logger.warn("Updated members for group '{}' but failed to update whenChanged: {}",
                        LogUtils.sanitize(groupDn), e.getMessage());
            }
        }

        return allAdded;
    }

    /**
     * Clears all values of the {@code member} attribute on the given group using a valueless REPLACE_ATTRIBUTE.
     */
    private boolean removeAllMembers(Name groupDn) {
        if (executionDryrun) {
            logger.debug("[DryRun] Would remove all members from group '{}'", LogUtils.sanitize(groupDn));
            return true;
        }
        try {
            long startMs = System.currentTimeMillis();
            ModificationItem clearMembersMod = new ModificationItem(
                    DirContext.REPLACE_ATTRIBUTE,
                    new BasicAttribute(Constants.LdapField.MEMBER)
            );
            ldapTemplate.modifyAttributes(groupDn, new ModificationItem[]{clearMembersMod});
            logger.debug("Removed all members from group '{}' in {} ms",
                    LogUtils.sanitize(groupDn), System.currentTimeMillis() - startMs);
            return true;
        } catch (Exception e) {
            logger.error("Failed to remove all members from group '{}': {}",
                    LogUtils.sanitize(groupDn), e.getMessage(), e);
            return false;
        }
    }

    /**
     * Adds each member DN to the group in its own individual LDAP ADD_ATTRIBUTE call.
     * Fast-fails immediately if the target group DN returns {@link NameNotFoundException} ({@code NO_SUCH_OBJECT})
     * so remaining members are not repeatedly sent against a non-visible group.
     */
    private boolean addMembersOneByOne(Name groupDn, Collection<String> memberDns) {
        if (memberDns == null || memberDns.isEmpty()) {
            logger.debug("addMembersOneByOne: no members to add for group '{}'", LogUtils.sanitize(groupDn));
            return true;
        }

        Set<String> uniqueMembers = new LinkedHashSet<>();
        for (String memberDn : memberDns) {
            if (StringUtils.isNotBlank(memberDn)) {
                uniqueMembers.add(toFullMemberDn(memberDn.trim()));
            }
        }
        if (uniqueMembers.isEmpty()) {
            return true;
        }

        if (executionDryrun) {
            logger.debug("[DryRun] Would add {} member(s) one by one to group '{}'",
                    uniqueMembers.size(), LogUtils.sanitize(groupDn));
            return true;
        }

        long batchStartMs = System.currentTimeMillis();
        boolean allSucceeded = true;
        int addedCount = 0;
        int index = 0;
        int total = uniqueMembers.size();
        for (String memberDn : uniqueMembers) {
            index++;
            long memberStartMs = System.currentTimeMillis();
            try {
                ModificationItem addMod = new ModificationItem(
                        DirContext.ADD_ATTRIBUTE,
                        new BasicAttribute(Constants.LdapField.MEMBER, memberDn)
                );
                ldapTemplate.modifyAttributes(groupDn, new ModificationItem[]{addMod});
                addedCount++;
                logger.debug("Added member [{}/{}] '{}' to group '{}' in {} ms",
                        index, total, LogUtils.sanitize(memberDn), LogUtils.sanitize(groupDn),
                        System.currentTimeMillis() - memberStartMs);
            } catch (AttributeInUseException alreadyPresent) {
                logger.debug("Member [{}/{}] '{}' already present on group '{}'; continuing",
                        index, total, LogUtils.sanitize(memberDn), LogUtils.sanitize(groupDn));
            } catch (NameNotFoundException groupNotFound) {
                logger.error("Group '{}' not found (NO_SUCH_OBJECT) while adding member [{}/{}] '{}'; aborting remaining {} member(s) for this group: {}",
                        LogUtils.sanitize(groupDn), index, total, LogUtils.sanitize(memberDn),
                        total - index, LogUtils.sanitize(groupNotFound.getMessage()));
                allSucceeded = false;
                break;
            } catch (Exception e) {
                logger.error("Failed to add member [{}/{}] '{}' to group '{}': {}",
                        index, total, LogUtils.sanitize(memberDn), LogUtils.sanitize(groupDn), e.getMessage(), e);
                allSucceeded = false;
            }
        }

        logger.info("Finished adding members one by one to group '{}': {}/{} succeeded",
                LogUtils.sanitize(groupDn), addedCount, total);
        logger.debug("addMembersOneByOne completed for group '{}' (succeeded={}/{}, allSucceeded={}, elapsedMs={})",
                LogUtils.sanitize(groupDn), addedCount, total, allSucceeded, System.currentTimeMillis() - batchStartMs);
        return allSucceeded;
    }

    // -------------------------------------------------------------------------
    // Membership Translation Helpers
    // -------------------------------------------------------------------------

    private List<String> convertMembershipListFromCMMP(@NotNull CMMPExchangeLdapGroup exchangeGroup)
            throws DirSyncApplicationException {
        logEntering();

        Set<Name> resolvedDns = resolveMemberRealDns(exchangeGroup);
        List<String> memberStrings = new ArrayList<>(resolvedDns.size());
        for (Name dn : resolvedDns) {
            memberStrings.add(toFullMemberDn(dn.toString()));
        }
        return memberStrings;
    }

    /**
     * Ensures a CMMP-DI member DN includes the target directory partition suffix
     * (e.g. {@code dc=cmmpdi,dc=hksarg}). Spring LDAP ODM stores {@code @Id} DNs relative to the
     * context base, whereas ApacheDS ({@code DkPartition}) requires full DNs in {@code member}
     * attributes or fails with {@code ERR_268 Cannot find a partition}.
     */
    public String toFullMemberDn(String memberDn) {
        if (StringUtils.isBlank(memberDn)) {
            return memberDn;
        }
        String trimmed = memberDn.trim();
        LdapName base = resolveTargetBaseDn();
        if (base == null || base.isEmpty()) {
            logger.debug("toFullMemberDn: target base DN not configured/resolved; leaving member DN '{}' unchanged",
                    LogUtils.sanitize(trimmed));
            return trimmed;
        }
        try {
            LdapName parsed = LdapUtils.newLdapName(trimmed);
            if (parsed.startsWith(base)) {
                return trimmed;
            }
            String qualified = LdapUtils.prepend(parsed, base).toString();
            logger.debug("toFullMemberDn: qualified '{}' -> '{}'",
                    LogUtils.sanitize(trimmed), LogUtils.sanitize(qualified));
            return qualified;
        } catch (Exception e) {
            logger.debug("Could not parse member DN '{}' for base suffix qualification: {}",
                    LogUtils.sanitize(trimmed), e.getMessage());
            return trimmed;
        }
    }

    private LdapName resolveTargetBaseDn() {
        if (StringUtils.isNotBlank(cmmpdiBaseDn)) {
            return LdapUtils.newLdapName(cmmpdiBaseDn);
        }
        ContextSource cs = ldapTemplate.getContextSource();
        if (cs instanceof PooledContextSource pooled) {
            cs = pooled.getContextSource();
        }
        if (cs instanceof BaseLdapPathContextSource baseCs) {
            return baseCs.getBaseLdapName();
        }
        return null;
    }

    private Set<Name> resolveMemberRealDns(@NotNull CMMPExchangeLdapGroup exchangeGroup)
            throws DirSyncApplicationException {
        String groupMail = StringUtils.isNotBlank(exchangeGroup.getMail())
                ? exchangeGroup.getMail()
                : exchangeGroup.getCn();

        List<String> sourceMemberDns = exchangeGroup.getMemberDNs();
        if (sourceMemberDns == null || sourceMemberDns.isEmpty()) {
            return Collections.emptySet();
        }

        logger.debug("Translating member list of Exchange group '{}' ({} source members)",
                groupMail, sourceMemberDns.size());

        Set<Name> translatedMemberDns = new LinkedHashSet<>();

        for (String eachMemberDn : sourceMemberDns) {
            if (StringUtils.isBlank(eachMemberDn)) {
                continue;
            }
            logger.debug("Querying Exchange cache using DN '{}'", eachMemberDn);
            String memberSmtp = normalizeEmail(exchangeCacheService.lookupSmtpByCMMPDN(eachMemberDn));
            if (memberSmtp.isEmpty()) {
                logger.warn("Member DN not found in Exchange cache (skipped): {}", eachMemberDn);
                continue;
            }

            Name targetDn = resolveCmmpdiMemberRealDn(memberSmtp);
            if (targetDn != null) {
                translatedMemberDns.add(targetDn);
            } else {
                logger.warn("SMTP '{}' (from '{}') not found in CMMP-DI user/group cache (skipped)",
                        memberSmtp, eachMemberDn);
            }
        }

        logger.debug("Translated '{}' members: {} in CMMP -> {} in CMMP-DI",
                groupMail, sourceMemberDns.size(), translatedMemberDns.size());

        return translatedMemberDns;
    }

    private Name resolveCmmpdiMemberRealDn(String memberSmtp) {
        CMMPDILdapUser cmmpdiUser = this.cmmpdiLdapCacheService.getCMMPDIUserDnBySMTP(memberSmtp);
        if (cmmpdiUser != null) {
            Name userDn = resolveUserDn(cmmpdiUser);
            if (userDn != null) {
                return userDn;
            }
        }

        CMMPDILdapGroup cmmpdiGroup = this.cmmpdiLdapCacheService.getCMMPDIGroupDnBySMTP(memberSmtp);
        if (cmmpdiGroup != null) {
            return resolveGroupDn(cmmpdiGroup);
        }

        return null;
    }

    // -------------------------------------------------------------------------
    // Bind / Upsert / OU Hierarchy Helpers
    // -------------------------------------------------------------------------

    private BindResult bindNewGroupEntry(DirContextAdapter context) {
        if (executionDryrun) {
            return BindResult.CREATED;
        }

        try {
            ldapTemplate.bind(context);
            return BindResult.CREATED;
        } catch (NameNotFoundException missingParent) {
            logger.warn("Parent OU missing while binding group '{}'; creating parent OU hierarchy and retrying.",
                    LogUtils.sanitize(context.getDn()));
            try {
                createParentOuHierarchyIfNotExists(context.getDn());
                ldapTemplate.bind(context);
                return BindResult.CREATED;
            } catch (NameAlreadyBoundException e) {
                logger.info("Group '{}' already exists; skipping creation.", LogUtils.sanitize(context.getDn()));
                return BindResult.ALREADY_EXISTS_SKIPPED;
            } catch (UncategorizedLdapException e) {
                if (isAlreadyExistsError(e)) {
                    logger.info("Group '{}' already exists; skipping creation.", LogUtils.sanitize(context.getDn()));
                    return BindResult.ALREADY_EXISTS_SKIPPED;
                }
                logger.error("Failed to bind group '{}' after OU creation: {}",
                        LogUtils.sanitize(context.getDn()), e.getMessage(), e);
                return BindResult.FAILED;
            } catch (Exception retryEx) {
                logger.error("Failed to bind group '{}' after OU creation: {}",
                        LogUtils.sanitize(context.getDn()), retryEx.getMessage(), retryEx);
                return BindResult.FAILED;
            }
        } catch (NameAlreadyBoundException e) {
            logger.info("Group '{}' already exists; skipping creation.", LogUtils.sanitize(context.getDn()));
            return BindResult.ALREADY_EXISTS_SKIPPED;
        } catch (UncategorizedLdapException e) {
            if (isAlreadyExistsError(e)) {
                logger.info("Group '{}' already exists; skipping creation.", LogUtils.sanitize(context.getDn()));
                return BindResult.ALREADY_EXISTS_SKIPPED;
            }
            logger.error("Failed to bind group '{}' (UncategorizedLdapException): {}",
                    LogUtils.sanitize(context.getDn()), e.getMessage(), e);
            return BindResult.FAILED;
        } catch (Exception e) {
            logger.error("Failed to bind group '{}': {}", LogUtils.sanitize(context.getDn()), e.getMessage(), e);
            return BindResult.FAILED;
        }
    }

    private boolean deleteCollidingUser(CMMPDILdapUser collidingUser) {
        Name userDn = resolveUserDn(collidingUser);
        if (userDn == null) {
            logger.warn("Colliding user has no valid DN (email='{}')", collidingUser.getEmail());
            return false;
        }

        if (executionDryrun) {
            logger.info("[DryRun] Would delete colliding user '{}'", userDn);
            return true;
        }

        try {
            ldapTemplate.unbind(userDn);
            return true;
        } catch (NameNotFoundException e) {
            logger.warn("Colliding user '{}' already absent in directory", userDn);
            return true;
        } catch (Exception e) {
            logger.error("Failed to delete colliding user '{}': {}", userDn, e.getMessage(), e);
            return false;
        }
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

    // -------------------------------------------------------------------------
    // General Utility Helpers
    // -------------------------------------------------------------------------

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
                ouList.add("Groups".equalsIgnoreCase(value) ? "Group" : value);
            }
        }
        return ouList.toArray(new String[0]);
    }

    private void addDiffIfChanged(List<ModificationItem> mods, String fieldName, String srcVal, String dstVal) {
        if (dstVal.equals(srcVal)) {
            return;
        }
        logger.debug("Detected {} difference, CMMP='{}', while CMMP-DI='{}'",
                LogUtils.sanitize(fieldName),
                LogUtils.redactIfSensitive(fieldName, srcVal),
                LogUtils.redactIfSensitive(fieldName, dstVal));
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

    private String normalizeProxyAddresses(String[] proxyAddresses) {
        if (proxyAddresses == null || proxyAddresses.length == 0) {
            return "";
        }
        return normalizeProxyStream(Arrays.asList(proxyAddresses));
    }

    private String normalizeProxyAddresses(Iterable<String> proxyAddresses) {
        if (proxyAddresses == null) {
            return "";
        }
        List<String> items = new ArrayList<>();
        proxyAddresses.forEach(items::add);
        return normalizeProxyStream(items);
    }

    private String normalizeProxyAddresses(String proxyAddresses) {
        if (StringUtils.isBlank(proxyAddresses)) {
            return "";
        }
        return normalizeProxyStream(Arrays.asList(proxyAddresses.split(",")));
    }

    private String normalizeProxyStream(Collection<String> rawAddresses) {
        return rawAddresses.stream()
                .filter(StringUtils::isNotBlank)
                .map(addr -> addr.replaceAll("(?i)smtp:", "").trim())
                .filter(StringUtils::isNotBlank)
                .sorted(String.CASE_INSENSITIVE_ORDER)
                .collect(Collectors.joining(","));
    }

    private Name resolveGroupDn(CMMPDILdapGroup group) {
        if (group.getRealDn() != null) {
            return group.getRealDn();
        }
        if (StringUtils.isNotBlank(group.getDn())) {
            return LdapNameBuilder.newInstance(group.getDn()).build();
        }
        return null;
    }

    private Name resolveUserDn(CMMPDILdapUser user) {
        if (user.getRealDn() != null) {
            return user.getRealDn();
        }
        if (StringUtils.isNotBlank(user.getDn())) {
            return LdapNameBuilder.newInstance(user.getDn()).build();
        }
        return null;
    }

    private String canonicalDnKey(String dnStr) {
        try {
            return LdapUtils.newLdapName(dnStr).toString().toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return dnStr.trim().toLowerCase(Locale.ROOT);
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

    private String normalizeEmail(String email) {
        return StringUtils.trimToEmpty(email).toLowerCase(Locale.ROOT);
    }

    private String toCleanString(Object value) {
        return value == null ? "" : value.toString().trim();
    }

    private void logEntering() {
        logger.log(Level.TRACE, Constants.Logging.ENTERING
                + LogUtils.getCurrentClassName() + "." + LogUtils.getCurrentMethodName());
    }
}