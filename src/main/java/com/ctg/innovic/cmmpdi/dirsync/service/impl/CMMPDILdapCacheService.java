package com.ctg.innovic.cmmpdi.dirsync.service.impl;

import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapGroup;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser;
import com.ctg.innovic.cmmpdi.dirsync.utils.Constants;
import com.ctg.innovic.cmmpdi.dirsync.utils.LogUtils;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.NotNull;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * In-memory lookup cache mapping lowercase SMTP email addresses to CMMP-DI BDO and WGD
 * LDAP user and group DTOs to minimize repetitive LDAP round-trips during directory sync.
 *
 * <p>When {@link #initCMMPDIBDO()} has been called (full sync), BDO lookups are served purely from memory.
 * When not preloaded (delta sync), {@link #getCMMPDIUserDnBySMTP} and {@link #getCMMPDIGroupDnBySMTP}
 * fall back to ad-hoc LDAP queries by {@code mail} and memoize both hits and misses for the run.
 */
@Service
public class CMMPDILdapCacheService {

    private static final Logger logger = LogManager.getLogger(CMMPDILdapCacheService.class);

    private final CMMPDILdapQueryService ldapQueryService;

    private final Map<String, CMMPDILdapUser> cmmpdiUserSMTP2DnMap;
    private final Map<String, CMMPDILdapGroup> cmmpdiGroupSMTP2DnMap;
    private final Set<String> negativeBdoUserSmtpCache;
    private final Set<String> negativeBdoGroupSmtpCache;
    private volatile boolean bdoPreloaded;

    private final Map<String, CMMPDILdapUser> cmmpdiWGDUserSMTP2DnMap;
    private final Map<String, CMMPDILdapGroup> cmmpdiWGDGroupSMTP2DnMap;


    public CMMPDILdapCacheService(CMMPDILdapQueryService ldapQueryService) {
        this.ldapQueryService = ldapQueryService;

        cmmpdiUserSMTP2DnMap = new ConcurrentHashMap<>();
        cmmpdiGroupSMTP2DnMap = new ConcurrentHashMap<>();
        negativeBdoUserSmtpCache = ConcurrentHashMap.newKeySet();
        negativeBdoGroupSmtpCache = ConcurrentHashMap.newKeySet();
        bdoPreloaded = false;
        cmmpdiWGDUserSMTP2DnMap = new ConcurrentHashMap<>();
        cmmpdiWGDGroupSMTP2DnMap = new ConcurrentHashMap<>();
    }

    // -------------------------------------------------------------------------
    // Cache Initialization
    // -------------------------------------------------------------------------

    /**
     * Reloads all CMMP-DI BDO users and groups from LDAP into the in-memory SMTP lookup maps.
     * Used by full sync ({@code --full-user}, {@code --full-group}), {@code --wgd}, and {@code --export}.
     * Delta sync ({@code --delta}) intentionally skips this preload and relies on lazy ad-hoc lookups.
     */
    public void initCMMPDIBDO() {
        logEntering();
        long startMs = System.currentTimeMillis();

        negativeBdoUserSmtpCache.clear();
        negativeBdoGroupSmtpCache.clear();

        logger.info("Initialising CMMP-DI BDO cache (users and groups)...");
        populateCache(cmmpdiUserSMTP2DnMap, ldapQueryService.listCMMPDIUsers(), CMMPDILdapUser::getEmail);
        logger.info("{} BDO user entries have been initialised.", cmmpdiUserSMTP2DnMap.size());

        logger.debug("Initialising CMMP-DI BDO groups...");
        populateCache(cmmpdiGroupSMTP2DnMap, ldapQueryService.listCMMPDIGroups(), CMMPDILdapGroup::getEmail);
        logger.info("{} BDO group entries have been initialised.", cmmpdiGroupSMTP2DnMap.size());

        // Mark preloaded so subsequent BDO cache misses return null without ad-hoc target LDAP lookups
        bdoPreloaded = true;
        logger.info("Completed CMMP-DI BDO cache initialisation (users={}, groups={}) in {} ms.",
                cmmpdiUserSMTP2DnMap.size(), cmmpdiGroupSMTP2DnMap.size(), System.currentTimeMillis() - startMs);
    }

    /**
     * Reloads all CMMP-DI WGD users and groups from LDAP into the in-memory SMTP lookup maps.
     */
    public void initCMMPDIWGD() {
        logEntering();
        long startMs = System.currentTimeMillis();

        logger.info("Initialising CMMP-DI WGD cache (users and groups)...");
        List<CMMPDILdapUser> wgdUsers = ldapQueryService.listCMMPDIWGDUsers();
        populateCache(cmmpdiWGDUserSMTP2DnMap, wgdUsers, CMMPDILdapUser::getEmail);

        if (logger.isDebugEnabled() && wgdUsers != null) {
            for (CMMPDILdapUser user : wgdUsers) {
                logger.debug("WGD User SMTP = {}, whenCreated = {}, whenChanged = {}",
                        LogUtils.sanitize(user.getEmail()), user.getWhenCreated(), user.getWhenChanged());
            }
        }
        logger.info("{} WGD user entries have been initialised.", cmmpdiWGDUserSMTP2DnMap.size());

        logger.debug("Initialising CMMP-DI WGD groups...");
        populateCache(cmmpdiWGDGroupSMTP2DnMap, ldapQueryService.listCMMPDIWGDGroups(), CMMPDILdapGroup::getEmail);
        logger.info("{} WGD group entries have been initialised.", cmmpdiWGDGroupSMTP2DnMap.size());
        logger.info("Completed CMMP-DI WGD cache initialisation (users={}, groups={}) in {} ms.",
                cmmpdiWGDUserSMTP2DnMap.size(), cmmpdiWGDGroupSMTP2DnMap.size(), System.currentTimeMillis() - startMs);
    }

    // -------------------------------------------------------------------------
    // Cache Mutations
    // -------------------------------------------------------------------------

    public void addUserCache(String smtp) {
        String key = normalizeEmail(smtp);
        if (key == null) {
            return;
        }
        List<CMMPDILdapUser> users = ldapQueryService.findUsersByEmail(key);
        if (CollectionUtils.isNotEmpty(users)) {
            addUserCache(users.get(0));
        }
    }

    public void addUserCache(CMMPDILdapUser user) {
        if (user == null) {
            return;
        }
        String key = normalizeEmail(user.getEmail());
        if (key != null) {
            negativeBdoUserSmtpCache.remove(key);
            cmmpdiUserSMTP2DnMap.put(key, user);
            logger.debug("Updated BDO user cache for smtp='{}', dn='{}'",
                    LogUtils.sanitize(key), LogUtils.sanitize(user.getDn()));
        }
    }

    public void removeUserCache(CMMPDILdapUser user) {
        if (user == null) {
            return;
        }
        String key = normalizeEmail(user.getEmail());
        if (key != null) {
            cmmpdiUserSMTP2DnMap.remove(key);
            if (!bdoPreloaded) {
                negativeBdoUserSmtpCache.add(key);
            }
            logger.debug("Removed BDO user cache for smtp='{}'", LogUtils.sanitize(key));
        }
    }

    public void addGroupCache(String smtp) {
        String key = normalizeEmail(smtp);
        if (key == null) {
            return;
        }
        List<CMMPDILdapGroup> groups = ldapQueryService.findGroupByEmail(key);
        if (CollectionUtils.isNotEmpty(groups)) {
            addGroupCache(groups.get(0));
        }
    }

    public void addGroupCache(CMMPDILdapGroup group) {
        if (group == null) {
            return;
        }
        String key = normalizeEmail(group.getEmail());
        if (key != null) {
            negativeBdoGroupSmtpCache.remove(key);
            cmmpdiGroupSMTP2DnMap.put(key, group);
            logger.debug("Updated BDO group cache for smtp='{}', dn='{}'",
                    LogUtils.sanitize(key), LogUtils.sanitize(group.getDn()));
        }
    }

    public void removeGroupCache(CMMPDILdapGroup group) {
        if (group == null) {
            return;
        }
        String key = normalizeEmail(group.getEmail());
        if (key != null) {
            cmmpdiGroupSMTP2DnMap.remove(key);
            if (!bdoPreloaded) {
                negativeBdoGroupSmtpCache.add(key);
            }
            logger.debug("Removed BDO group cache for smtp='{}'", LogUtils.sanitize(key));
        }
    }

    // -------------------------------------------------------------------------
    // Cache Lookups
    // -------------------------------------------------------------------------

    public CMMPDILdapUser getCMMPDIUserDnBySMTP(@NotNull String smtp) {
        String key = normalizeEmail(smtp);
        if (key == null) {
            return null;
        }
        CMMPDILdapUser cached = cmmpdiUserSMTP2DnMap.get(key);
        if (cached != null) {
            logger.debug("Target BDO user cache HIT: smtp='{}' -> dn='{}' (preloaded={})",
                    LogUtils.sanitize(key), LogUtils.sanitize(cached.getDn()), bdoPreloaded);
            return cached;
        }
        if (bdoPreloaded) {
            logger.debug("Target BDO user cache MISS (preloaded mode): smtp='{}'", LogUtils.sanitize(key));
            return null;
        }
        if (negativeBdoUserSmtpCache.contains(key)) {
            logger.debug("Target BDO user negative-cache HIT (skipping repeat LDAP query): smtp='{}'",
                    LogUtils.sanitize(key));
            return null;
        }

        // Ad-hoc on-demand lookup fallback (delta mode)
        long startMs = System.currentTimeMillis();
        CMMPDILdapUser found = ldapQueryService.findOneCMMPDIUserByEmail(key);
        if (found != null) {
            cmmpdiUserSMTP2DnMap.put(key, found);
            logger.debug("Ad-hoc CMMP-DI user lookup resolved smtp='{}' -> dn='{}' in {} ms (memoized)",
                    LogUtils.sanitize(key), LogUtils.sanitize(found.getDn()), System.currentTimeMillis() - startMs);
            return found;
        }
        negativeBdoUserSmtpCache.add(key);
        logger.debug("Ad-hoc CMMP-DI user lookup found no match for smtp='{}' in {} ms (negative-cached)",
                LogUtils.sanitize(key), System.currentTimeMillis() - startMs);
        return null;
    }

    public CMMPDILdapGroup getCMMPDIGroupDnBySMTP(@NotNull String smtp) {
        String key = normalizeEmail(smtp);
        if (key == null) {
            return null;
        }
        CMMPDILdapGroup cached = cmmpdiGroupSMTP2DnMap.get(key);
        if (cached != null) {
            logger.debug("Target BDO group cache HIT: smtp='{}' -> dn='{}' (preloaded={})",
                    LogUtils.sanitize(key), LogUtils.sanitize(cached.getDn()), bdoPreloaded);
            return cached;
        }
        if (bdoPreloaded) {
            logger.debug("Target BDO group cache MISS (preloaded mode): smtp='{}'", LogUtils.sanitize(key));
            return null;
        }
        if (negativeBdoGroupSmtpCache.contains(key)) {
            logger.debug("Target BDO group negative-cache HIT (skipping repeat LDAP query): smtp='{}'",
                    LogUtils.sanitize(key));
            return null;
        }

        // Ad-hoc on-demand lookup fallback (delta mode)
        long startMs = System.currentTimeMillis();
        CMMPDILdapGroup found = ldapQueryService.findOneCMMPDIGroupByEmail(key);
        if (found != null) {
            cmmpdiGroupSMTP2DnMap.put(key, found);
            logger.debug("Ad-hoc CMMP-DI group lookup resolved smtp='{}' -> dn='{}' in {} ms (memoized)",
                    LogUtils.sanitize(key), LogUtils.sanitize(found.getDn()), System.currentTimeMillis() - startMs);
            return found;
        }
        negativeBdoGroupSmtpCache.add(key);
        logger.debug("Ad-hoc CMMP-DI group lookup found no match for smtp='{}' in {} ms (negative-cached)",
                LogUtils.sanitize(key), System.currentTimeMillis() - startMs);
        return null;
    }

    public List<CMMPDILdapUser> getAllBDOUsersFromBDOFromCache() {
        return new ArrayList<>(cmmpdiUserSMTP2DnMap.values());
    }

    public List<CMMPDILdapGroup> getAllBDOGroupsFromBDOFromCache() {
        return new ArrayList<>(cmmpdiGroupSMTP2DnMap.values());
    }

    public List<CMMPDILdapUser> getWGDUsersFromWGDFromCache() {
        return new ArrayList<>(cmmpdiWGDUserSMTP2DnMap.values());
    }

    public List<CMMPDILdapGroup> getWGDGroupsFromWGDFromCache() {
        return new ArrayList<>(this.cmmpdiWGDGroupSMTP2DnMap.values());
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private <T> void populateCache(Map<String, T> targetMap, List<T> entries, Function<T, String> emailExtractor) {
        targetMap.clear();
        if (entries == null) {
            return;
        }
        for (T entry : entries) {
            String key = normalizeEmail(emailExtractor.apply(entry));
            if (key != null) {
                targetMap.put(key, entry);
            }
        }
    }

    private static String normalizeEmail(String email) {
        String trimmed = StringUtils.trimToNull(email);
        return trimmed != null ? trimmed.toLowerCase() : null;
    }

    private void logEntering() {
        logger.log(Level.TRACE, Constants.Logging.ENTERING + LogUtils.getCurrentClassName() + "." + LogUtils.getCurrentMethodName());
    }
}