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
import javax.naming.directory.Attribute;
import javax.naming.directory.Attributes;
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
import java.util.stream.Collectors;

@Service
public class CMMPDILdapGroupService {

    private static final Logger logger = LogManager.getLogger(CMMPDILdapGroupService.class);

    private static final DateTimeFormatter LDAP_TIMESTAMP_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss.S'Z'").withZone(ZoneOffset.UTC);

    private static final Set<String> SKIP_ON_UPDATE = Set.of(
            Constants.LdapField.OBJECT_CLASS.toLowerCase(Locale.ROOT),
            Constants.LdapField.WHEN_CREATED.toLowerCase(Locale.ROOT),
            Constants.LdapField.CN.toLowerCase(Locale.ROOT)
    );

    private final boolean executionDryrun;
    private final CMMPDILdapCacheService cmmpdiLdapCacheService;
    private final CMMPCacheService exchangeCacheService;
    private final LdapTemplate ldapTemplate;
    private final CMMPDILdapQueryService cmmpdiLdapQueryService;

    public CMMPDILdapGroupService(
            @Value("${execution.dryrun:false}") boolean executionDryrun,
            CMMPDILdapCacheService cmmpdiLdapCacheService,
            CMMPCacheService exchangeCacheService,
            @Qualifier("cmmpdiLdapTemplate") LdapTemplate ldapTemplate,
            CMMPDILdapQueryService cmmpdiLdapQueryService) {
        this.executionDryrun = executionDryrun;
        this.cmmpdiLdapCacheService = cmmpdiLdapCacheService;
        this.exchangeCacheService = exchangeCacheService;
        this.ldapTemplate = ldapTemplate;
        this.cmmpdiLdapQueryService = cmmpdiLdapQueryService;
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

        Collection<Name> members = cmmpdiGroup.getMembers();
        if (members != null && !members.isEmpty()) {
            Set<String> uniqueMembers = members.stream()
                    .filter(Objects::nonNull)
                    .map(Name::toString)
                    .filter(StringUtils::isNotBlank)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            if (!uniqueMembers.isEmpty()) {
                context.setAttributeValues(Constants.LdapField.MEMBER, uniqueMembers.toArray(new String[0]));
            }
        }

        logger.debug("Prepared WGD Group DN='{}', memberCount={}, dryRun={}",
                LogUtils.sanitize(dn), members != null ? members.size() : 0, executionDryrun);
        return bindOrUpdateGroup(context, true);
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
/*
    public boolean createCMMPDIGroup(@NotNull CMMPExchangeLdapGroup exchangeGroup)
            throws InvalidNameException, DirSyncApplicationException {
        logEntering();

        String smtp = normalizeEmail(exchangeGroup.getMail());
        String cn = getLocalPart(smtp);
        if (cn == null) {
            logger.error("Cannot create BDO group: invalid or missing email '{}'", exchangeGroup.getMail());
            return false;
        }

        LdapNameBuilder builder = LdapNameBuilder.newInstance(Constants.LdapOu.BDO);
        String[] ous = extractOus(Objects.toString(exchangeGroup.getDn(), ""));
        for (int i = ous.length - 2; i >= 0; i--) {
            builder.add("ou", ous[i]);
        }

        Name dn = builder.add("cn", cn).build();
        logger.debug("Generate BDO Group DN = {}", dn);

        DirContextAdapter context = new DirContextAdapter(dn);
        context.setUpdateMode(false);
        context.setAttributeValues(Constants.LdapField.OBJECT_CLASS, new String[]{
                "top", "posixGroup", "group"
        });
        context.setAttributeValues(Constants.LdapField.OU_PATH, buildOuPaths(dn));

        String now = LDAP_TIMESTAMP_FORMAT.format(Instant.now());
        context.setAttributeValue(Constants.LdapField.MAIL, smtp);
        // CN must match the RDN value to avoid LDAP Error 64 (Naming Violation)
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

        List<String> translatedMembers = this.convertMembershipListFromCMMP(exchangeGroup);
        if (!translatedMembers.isEmpty()) {
            context.setAttributeValues(Constants.LdapField.MEMBER, translatedMembers.toArray(new String[0]));
        }

        logger.debug("BDO Group context = {}", context);
        return bindOrUpdateGroup(context, false);
    }
*/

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
        DirContextOperations existing = findExistingGroupContext(targetDn, smtp, cn);
        if (existing != null) {
            return updateExistingGroupContext(exchangeGroup, existing);
        }

        // 2. Group does not exist — build new entry context
        DirContextAdapter context = buildBdoGroupContext(exchangeGroup, targetDn, smtp, cn);
        logger.debug("Binding new BDO Group DN='{}', dryRun={}", LogUtils.sanitize(targetDn), executionDryrun);

        if (executionDryrun) {
            logger.debug("[DryRun] Skipping LDAP bind for BDO Group DN='{}'", LogUtils.sanitize(targetDn));
            return true;
        }

        try {
            ldapTemplate.bind(context);
            cmmpdiLdapCacheService.addGroupCache(smtp);
            return true;
        } catch (NameNotFoundException missingParent) {
            logger.warn("Parent OU missing for '{}'; creating OU hierarchy and retrying bind.", targetDn);
            try {
                createParentOuHierarchyIfNotExists(targetDn);
                ldapTemplate.bind(context);
                cmmpdiLdapCacheService.addGroupCache(smtp);
                return true;
            } catch (NameAlreadyBoundException e) {
                return retryUpdateAfterCollision(exchangeGroup, targetDn, smtp, cn);
            } catch (UncategorizedLdapException e) {
                if (isAlreadyExistsError(e)) {
                    return retryUpdateAfterCollision(exchangeGroup, targetDn, smtp, cn);
                }
                logger.error("Failed to bind group '{}' after OU creation: {}", targetDn, e.getMessage(), e);
                return false;
            } catch (Exception retryEx) {
                logger.error("Failed to bind group '{}' after OU creation: {}", targetDn, retryEx.getMessage(), retryEx);
                return false;
            }
        } catch (NameAlreadyBoundException e) {
            // Race condition or server-side uniqueness collision
            return retryUpdateAfterCollision(exchangeGroup, targetDn, smtp, cn);
        } catch (UncategorizedLdapException e) {
            if (isAlreadyExistsError(e)) {
                return retryUpdateAfterCollision(exchangeGroup, targetDn, smtp, cn);
            }
            logger.error("Failed to bind group '{}' (UncategorizedLdapException): {}", targetDn, e.getMessage(), e);
            return false;
        } catch (Exception e) {
            logger.error("Failed to bind group '{}': {}", targetDn, e.getMessage(), e);
            return false;
        }
    }
    private DirContextAdapter buildBdoGroupContext(
            CMMPExchangeLdapGroup exchangeGroup,
            Name dn,
            String smtp,
            String cn) throws DirSyncApplicationException {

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

        List<String> translatedMembers = this.convertMembershipListFromCMMP(exchangeGroup);
        if (!translatedMembers.isEmpty()) {
            context.setAttributeValues(Constants.LdapField.MEMBER, translatedMembers.toArray(new String[0]));
        }

        return context;
    }

    private DirContextOperations findExistingGroupContext(Name targetDn, String smtp, String cn) {
        try {
            return ldapTemplate.lookupContext(targetDn);
        } catch (NameNotFoundException notAtTargetDn) {
            // Fallback search across OUs in case the server enforces global uniqueness on mail or cn
            LdapQuery query = LdapQueryBuilder.query()
                    .base(Constants.LdapOu.BDO)
                    .where(Constants.LdapField.OBJECT_CLASS).is("group")
                    .and(LdapQueryBuilder.query()
                            .where(Constants.LdapField.MAIL).is(smtp)
                            .or(Constants.LdapField.CN).is(cn));

            List<DirContextOperations> matches = ldapTemplate.search(
                    query,
                    (ContextMapper<DirContextOperations>) ctx -> (DirContextOperations) ctx
            );
            if (matches.isEmpty()) {
                return null;
            }
            Name existingDn = matches.get(0).getDn();
            logger.warn("Group (mail='{}', cn='{}') already exists at '{}' instead of '{}'; updating existing entry.",
                    smtp, cn, existingDn, targetDn);
            return ldapTemplate.lookupContext(existingDn);
        }
    }

    private boolean retryUpdateAfterCollision(
            CMMPExchangeLdapGroup exchangeGroup,
            Name targetDn,
            String smtp,
            String cn) throws DirSyncApplicationException {

        DirContextOperations existing = findExistingGroupContext(targetDn, smtp, cn);
        if (existing == null) {
            logger.error("Server reported group '{}' already exists, but lookup returned no match.", targetDn);
            return false;
        }
        return updateExistingGroupContext(exchangeGroup, existing);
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

        // Apply ADD before REMOVE in one atomic modify request
        if (!toAdd.isEmpty()) {
            BasicAttribute addAttr = new BasicAttribute(Constants.LdapField.MEMBER);
            toAdd.forEach(addAttr::add);
            mods.add(new ModificationItem(DirContext.ADD_ATTRIBUTE, addAttr));
        }
        if (!toRemove.isEmpty()) {
            BasicAttribute removeAttr = new BasicAttribute(Constants.LdapField.MEMBER);
            toRemove.forEach(removeAttr::add);
            mods.add(new ModificationItem(DirContext.REMOVE_ATTRIBUTE, removeAttr));
        }

        if (mods.isEmpty()) {
            logger.debug("No changes detected during group upsert for '{}'", existingDn);
            return true;
        }

        mods.add(new ModificationItem(DirContext.REPLACE_ATTRIBUTE,
                new BasicAttribute(Constants.LdapField.WHEN_CHANGED, LDAP_TIMESTAMP_FORMAT.format(Instant.now()))));

        mods.forEach(mod -> logger.info("{} {}", existingDn, mod));

        if (executionDryrun) {
            return true;
        }

        try {
            ldapTemplate.modifyAttributes(existingDn, mods.toArray(new ModificationItem[0]));
            return true;
        } catch (Exception e) {
            logger.error("Failed to update group '{}': {}", existingDn, e.getMessage(), e);
            return false;
        }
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
                    String trimmed = member.toString().trim();
                    targetMembersByKey.putIfAbsent(canonicalDnKey(trimmed), trimmed);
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

        // Apply ADD before REMOVE in one atomic modify request
        if (!toAdd.isEmpty()) {
            BasicAttribute addAttr = new BasicAttribute(Constants.LdapField.MEMBER);
            toAdd.forEach(addAttr::add);
            mods.add(new ModificationItem(DirContext.ADD_ATTRIBUTE, addAttr));
        }
        if (!toRemove.isEmpty()) {
            BasicAttribute removeAttr = new BasicAttribute(Constants.LdapField.MEMBER);
            toRemove.forEach(removeAttr::add);
            mods.add(new ModificationItem(DirContext.REMOVE_ATTRIBUTE, removeAttr));
        }

        if (mods.isEmpty()) {
            logger.debug("No difference detected for WGD group '{}'", dn);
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
            logger.error("Failed to update WGD group '{}': {}", dn, e.getMessage(), e);
            return false;
        }
    }

    private boolean updateGroupMembership(
            @NotNull CMMPExchangeLdapGroup exchangeGroup,
            @NotNull CMMPDILdapGroup cmmpdiGroup) throws DirSyncApplicationException {
        logEntering();

        Name groupDn = resolveGroupDn(cmmpdiGroup);
        if (groupDn == null) {
            logger.error("Cannot update group membership: missing DN for email '{}'", cmmpdiGroup.getEmail());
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
            logger.debug("No membership changes for group '{}' ({} members)", groupDn, existingByKey.size());
            return true;
        }

        logger.info("Updating membership for group '{}': +{} added, -{} removed (existing={}, target={})",
                groupDn, toAdd.size(), toRemove.size(), existingByKey.size(), targetByKey.size());

        // Apply ADD before REMOVE in a single atomic MODIFY request so member count never transiently hits 0
        List<ModificationItem> mods = new ArrayList<>();
        if (!toAdd.isEmpty()) {
            BasicAttribute addAttr = new BasicAttribute(Constants.LdapField.MEMBER);
            toAdd.forEach(addAttr::add);
            mods.add(new ModificationItem(DirContext.ADD_ATTRIBUTE, addAttr));
        }
        if (!toRemove.isEmpty()) {
            BasicAttribute removeAttr = new BasicAttribute(Constants.LdapField.MEMBER);
            toRemove.forEach(removeAttr::add);
            mods.add(new ModificationItem(DirContext.REMOVE_ATTRIBUTE, removeAttr));
        }
        mods.add(new ModificationItem(DirContext.REPLACE_ATTRIBUTE,
                new BasicAttribute(Constants.LdapField.WHEN_CHANGED, LDAP_TIMESTAMP_FORMAT.format(Instant.now()))));

        if (logger.isDebugEnabled()) {
            mods.forEach(mod -> logger.debug("{} {}", groupDn, mod));
        }

        if (executionDryrun) {
            return true;
        }

        try {
            ldapTemplate.modifyAttributes(groupDn, mods.toArray(new ModificationItem[0]));
            return true;
        } catch (Exception e) {
            logger.error("Failed to update membership for group '{}': {}", groupDn, e.getMessage(), e);
            return false;
        }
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
            memberStrings.add(dn.toString());
        }
        return memberStrings;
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

    private boolean bindOrUpdateGroup(DirContextAdapter context, boolean skipIfExists) {
        if (executionDryrun) {
            return true;
        }

        try {
            ldapTemplate.bind(context);
            return true;
        } catch (NameNotFoundException missingParent) {
            logger.warn("Parent OU missing while binding group '{}'; creating parent OU hierarchy and retrying.",
                    context.getDn());
            try {
                createParentOuHierarchyIfNotExists(context.getDn());
                ldapTemplate.bind(context);
                return true;
            } catch (NameAlreadyBoundException e) {
                return handleExistingGroupOnBind(context, skipIfExists);
            } catch (UncategorizedLdapException e) {
                if (isAlreadyExistsError(e)) {
                    return handleExistingGroupOnBind(context, skipIfExists);
                }
                logger.error("Failed to bind group '{}' after OU creation: {}", context.getDn(), e.getMessage(), e);
                return false;
            } catch (Exception retryEx) {
                logger.error("Failed to bind group '{}' after OU creation: {}",
                        context.getDn(), retryEx.getMessage(), retryEx);
                return false;
            }
        } catch (NameAlreadyBoundException e) {
            return handleExistingGroupOnBind(context, skipIfExists);
        } catch (UncategorizedLdapException e) {
            if (isAlreadyExistsError(e)) {
                return handleExistingGroupOnBind(context, skipIfExists);
            }
            logger.error("Failed to bind group '{}' (UncategorizedLdapException): {}",
                    context.getDn(), e.getMessage(), e);
            return false;
        } catch (Exception e) {
            logger.error("Failed to bind group '{}': {}", context.getDn(), e.getMessage(), e);
            return false;
        }
    }

    private boolean handleExistingGroupOnBind(DirContextAdapter context, boolean skipIfExists) {
        if (skipIfExists) {
            logger.info("Group '{}' already exists; skipping update as requested.", context.getDn());
            return true;
        }

        try {
            DirContextOperations existing = findExistingGroup(context);
            if (existing == null) {
                logger.error("Server reported group '{}' already exists, but lookup returned no match.",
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

            logger.debug("Updating existing LDAP group context at DN '{}'", existing.getDn());
            ldapTemplate.modifyAttributes(existing);
            return true;
        } catch (Exception e) {
            logger.error("Failed to update existing group '{}': {}", context.getDn(), e.getMessage(), e);
            return false;
        }
    }

    private DirContextOperations findExistingGroup(DirContextAdapter context) {
        try {
            return ldapTemplate.lookupContext(context.getDn());
        } catch (NameNotFoundException notFoundAtTargetDn) {
            String cn = context.getStringAttribute(Constants.LdapField.CN);
            if (StringUtils.isBlank(cn)) {
                return null;
            }
            LdapQuery query = LdapQueryBuilder.query()
                    .where(Constants.LdapField.OBJECT_CLASS).is("group")
                    .and(Constants.LdapField.CN).is(cn);
            List<DirContextOperations> matches = ldapTemplate.search(
                    query,
                    (ContextMapper<DirContextOperations>) ctx -> (DirContextOperations) ctx
            );
            if (matches.isEmpty()) {
                return null;
            }
            Name existingDn = matches.get(0).getDn();
            logger.warn("Group cn='{}' already exists under different DN '{}' (target was '{}'); updating in place.",
                    cn, existingDn, context.getDn());
            return ldapTemplate.lookupContext(existingDn);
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