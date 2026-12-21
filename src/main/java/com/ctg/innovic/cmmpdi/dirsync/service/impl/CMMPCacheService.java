package com.ctg.innovic.cmmpdi.dirsync.service.impl;

import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPExchangeLdapGroup;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPExchangeLdapUser;
import com.ctg.innovic.cmmpdi.dirsync.utils.Constants;
import com.ctg.innovic.cmmpdi.dirsync.utils.LogUtils;
import com.unboundid.util.NotNull;
import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory lookup cache for source CMMP Exchange LDAP entries, primarily mapping
 * lowercase source Distinguished Names (DN) to lowercase SMTP email addresses.
 *
 * <p>Operates in two modes depending on the sync entry point:
 * <ul>
 *   <li><b>Preloaded mode ({@code --full-group}):</b> {@link #initDN2SMTP()} loads all source
 *       groups and users upfront using paged queries (default 1000/page, 1s sleep). Lookups
 *       are served purely from memory with no further source LDAP round-trips.</li>
 *   <li><b>Lazy / on-demand mode ({@code --delta}):</b> {@link #initDN2SMTP()} is NOT called.
 *       {@link #lookupSmtpByCMMPDN(String)} falls back to a single-entry {@code mail}-only
 *       source LDAP lookup on cache miss, memoizing both hits and negative misses for the run.</li>
 * </ul>
 */
@Service
public class CMMPCacheService {

    private static final Logger logger = LogManager.getLogger(CMMPCacheService.class);

    public static final int DEFAULT_DN2SMTP_PAGE_SIZE = 1000;
    public static final long DEFAULT_DN2SMTP_PAGE_DELAY_MS = 1000L;

    private final CMMPLdapQueryService cmmpLdapQueryService;
    private final int dn2SmtpPageSize;
    private final long dn2SmtpPageDelayMs;

    private final Map<String, String> cmmpDN2SmtpMap;
    private final Set<String> negativeDnCache;
    private volatile boolean dn2SmtpPreloaded;

    private final Map<String, CMMPExchangeLdapUser> cmmpSmtp2UserMap;

    private final Map<String, CMMPExchangeLdapGroup> cmmpSmtp2GroupMap;


    public CMMPCacheService(CMMPLdapQueryService cmmpLdapQueryService) {
        this(cmmpLdapQueryService, DEFAULT_DN2SMTP_PAGE_SIZE, DEFAULT_DN2SMTP_PAGE_DELAY_MS);
    }

    @Autowired
    public CMMPCacheService(
            CMMPLdapQueryService cmmpLdapQueryService,
            @Value("${sync.source.dn2smtp.page-size:1000}") int dn2SmtpPageSize,
            @Value("${sync.source.dn2smtp.page-delay-ms:1000}") long dn2SmtpPageDelayMs) {
        this.cmmpDN2SmtpMap = new ConcurrentHashMap<>();
        this.negativeDnCache = ConcurrentHashMap.newKeySet();
        this.dn2SmtpPreloaded = false;
        this.cmmpSmtp2UserMap = new ConcurrentHashMap<>();
        this.cmmpSmtp2GroupMap = new ConcurrentHashMap<>();
        this.cmmpLdapQueryService = cmmpLdapQueryService;
        this.dn2SmtpPageSize = dn2SmtpPageSize > 0 ? dn2SmtpPageSize : DEFAULT_DN2SMTP_PAGE_SIZE;
        this.dn2SmtpPageDelayMs = Math.max(0L, dn2SmtpPageDelayMs);
    }

    /**
     * Preloads all source Exchange BDO groups and users into {@code cmmpDN2SmtpMap}
     * using a lightweight LDAP projection ({@code distinguishedName} and {@code mail} only)
     * so group member DNs can be translated to SMTP addresses purely in memory during full sync
     * without transferring full user/group payloads (binary certificates or member lists).
     */
    public void initDN2SMTP() {
        long startMs = System.currentTimeMillis();
        this.cmmpDN2SmtpMap.clear();
        this.negativeDnCache.clear();

        // Step 1: Load source Exchange group DN -> mail mappings under OU=CMMPBDOs
        logger.info("Initialising source CMMP DN->SMTP cache (pageSize={}, pageDelayMs={})...",
                dn2SmtpPageSize, dn2SmtpPageDelayMs);
        Map<String, String> groupDnToMail = this.cmmpLdapQueryService.fetchDnToMailMapUnderOU(
                Constants.LdapOu.CMMP_BASE, "group", dn2SmtpPageSize, dn2SmtpPageDelayMs);
        if (groupDnToMail != null) {
            this.cmmpDN2SmtpMap.putAll(groupDnToMail);
        }
        logger.info("{} source BDO group entries indexed into DN->SMTP cache.",
                groupDnToMail != null ? groupDnToMail.size() : 0);

        // Step 2: Load source Exchange user DN -> mail mappings under OU=CMMPBDOs
        logger.debug("Initialising source CMMP BDO users (pageSize={}, pageDelayMs={})...",
                dn2SmtpPageSize, dn2SmtpPageDelayMs);
        Map<String, String> userDnToMail = this.cmmpLdapQueryService.fetchDnToMailMapUnderOU(
                Constants.LdapOu.CMMP_BASE, "user", dn2SmtpPageSize, dn2SmtpPageDelayMs);
        if (userDnToMail != null) {
            this.cmmpDN2SmtpMap.putAll(userDnToMail);
        }
        logger.info("{} source BDO user entries indexed into DN->SMTP cache.",
                userDnToMail != null ? userDnToMail.size() : 0);

        // Mark preloaded so subsequent cache misses do not trigger ad-hoc LDAP lookups
        this.dn2SmtpPreloaded = true;
        logger.info("Initialised source CMMP DN->SMTP cache with {} total entries in {} ms.",
                cmmpDN2SmtpMap.size(), System.currentTimeMillis() - startMs);
    }

    private void addCache(@NotNull String key, @NotNull String value) {
        this.cmmpDN2SmtpMap.put(key, value);
    }

    /**
     * Resolves a source CMMP Exchange DN to its lowercase SMTP address.
     *
     * <p>When {@link #initDN2SMTP()} has been called (full sync), lookups are served purely from memory.
     * When not preloaded (delta sync), cache misses fall back to a lightweight ad-hoc source LDAP lookup
     * and memoize both hits and misses for the duration of the run.
     */
    public String lookupSmtpByCMMPDN(@NotNull String dn) {
        if (StringUtils.isBlank(dn)) {
            return null;
        }
        String trimmed = dn.trim();
        String key = trimmed.toLowerCase(Locale.ROOT);

        String cached = this.cmmpDN2SmtpMap.get(key);
        if (cached != null) {
            logger.debug("Source DN->SMTP cache HIT: dn='{}' -> smtp='{}' (preloaded={})",
                    LogUtils.sanitize(trimmed), LogUtils.sanitize(cached), dn2SmtpPreloaded);
            return cached;
        }
        if (dn2SmtpPreloaded) {
            logger.debug("Source DN->SMTP cache MISS (preloaded mode, no LDAP fallback): dn='{}'",
                    LogUtils.sanitize(trimmed));
            return null;
        }
        if (negativeDnCache.contains(key)) {
            logger.debug("Source DN->SMTP negative-cache HIT (skipping repeat LDAP query): dn='{}'",
                    LogUtils.sanitize(trimmed));
            return null;
        }

        String smtp = StringUtils.trimToNull(cmmpLdapQueryService.lookupMailByDn(trimmed));
        if (smtp != null) {
            String lowerSmtp = smtp.toLowerCase(Locale.ROOT);
            this.cmmpDN2SmtpMap.put(key, lowerSmtp);
            logger.debug("Ad-hoc source LDAP lookup resolved DN='{}' -> smtp='{}' (memoized, cacheSize={})",
                    LogUtils.sanitize(trimmed), LogUtils.sanitize(lowerSmtp), cmmpDN2SmtpMap.size());
            return lowerSmtp;
        }

        negativeDnCache.add(key);
        logger.debug("Ad-hoc source LDAP lookup found no mail for DN='{}' (negative-cached, negCacheSize={})",
                LogUtils.sanitize(trimmed), negativeDnCache.size());
        return null;
    }

    public void addUserCache(@NotNull CMMPExchangeLdapUser user) {
        if ( user != null && user.getMail() != null ) {
            cmmpSmtp2UserMap.put(user.getMail().toLowerCase(), user);
        }
    }

    public CMMPExchangeLdapUser getUserFromCacheBySMTP(@NotNull String smtp) {
        return this.cmmpSmtp2UserMap.get(smtp.toLowerCase());
    }

    public void addGroupCache(@NotNull CMMPExchangeLdapGroup group) {
        if ( group != null && group.getMail() != null ) {
            cmmpSmtp2GroupMap.put(group.getMail().toLowerCase(), group);
        }
    }

    public CMMPExchangeLdapGroup getGroupFromCacheBySMTP(@NotNull String smtp) {
        return this.cmmpSmtp2GroupMap.get(smtp.toLowerCase());
    }

    protected Map<String, CMMPExchangeLdapUser> getCmmpSmtp2UserMap() {
        return cmmpSmtp2UserMap;
    }

    protected Map<String, CMMPExchangeLdapGroup> getCmmpSmtp2GroupMap() {
        return cmmpSmtp2GroupMap;
    }
}
