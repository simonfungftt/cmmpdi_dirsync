package com.ctg.innovic.cmmpdi.dirsync.service.impl;

import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPExchangeLdapGroup;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPExchangeLdapUser;
import com.ctg.innovic.cmmpdi.dirsync.service.CMMPLdapService;
import com.ctg.innovic.cmmpdi.dirsync.utils.Constants;
import com.ctg.innovic.cmmpdi.dirsync.utils.LdapPagingUtils;
import com.ctg.innovic.cmmpdi.dirsync.utils.LdapTimeUtils;
import com.ctg.innovic.cmmpdi.dirsync.utils.LogUtils;
import com.unboundid.util.NotNull;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.ldap.NameNotFoundException;
import org.springframework.ldap.core.ContextMapper;
import org.springframework.ldap.core.ContextSource;
import org.springframework.ldap.core.DirContextOperations;
import org.springframework.ldap.core.LdapTemplate;
import org.springframework.ldap.core.support.BaseLdapPathContextSource;
import org.springframework.ldap.pool2.factory.PooledContextSource;
import org.springframework.ldap.query.LdapQuery;
import org.springframework.ldap.query.LdapQueryBuilder;
import org.springframework.ldap.support.LdapUtils;
import org.springframework.stereotype.Service;

import javax.naming.ldap.LdapName;
import java.time.Instant;
import java.util.List;

@Service
public class CMMPLdapQueryService implements CMMPLdapService {

    private static final Logger logger = LogManager.getLogger(CMMPLdapQueryService.class);

    public static final long DEFAULT_SOURCE_PAGE_DELAY_MS = 1000L;

    private final LdapTemplate ldapTemplate;
    private final int sourcePageSize;
    private final long sourcePageDelayMs;
    private final String cmmpBaseDn;

    public CMMPLdapQueryService(LdapTemplate ldapTemplate) {
        this(ldapTemplate, LdapPagingUtils.DEFAULT_PAGE_SIZE, DEFAULT_SOURCE_PAGE_DELAY_MS, "");
    }

    @Autowired
    public CMMPLdapQueryService(
            @Qualifier("cmmpLdapTemplate") LdapTemplate ldapTemplate,
            @Value("${sync.source.page-size:1000}") int sourcePageSize,
            @Value("${sync.source.page-delay-ms:1000}") long sourcePageDelayMs,
            @Value("${cmmp.bdo.baseOU:}") String cmmpBaseDn) {
        this.ldapTemplate = ldapTemplate;
        this.sourcePageSize = sourcePageSize > 0 ? sourcePageSize : LdapPagingUtils.DEFAULT_PAGE_SIZE;
        this.sourcePageDelayMs = Math.max(0L, sourcePageDelayMs);
        this.cmmpBaseDn = StringUtils.trimToEmpty(cmmpBaseDn);
    }


    public CMMPExchangeLdapGroup dipGroupBySMTP(@NotNull String pSMTP) {

        String _logMessage = Constants.Logging.ENTERING + LogUtils.getCurrentClassName() + "." + LogUtils.getCurrentMethodName();
        logger.log(Level.TRACE, _logMessage);

        CMMPExchangeLdapGroup _group = null;

        logger.log(Level.INFO, "Trying to fetch CMMP group where mail = %s", pSMTP);

        LdapQuery _query = LdapQueryBuilder.query()
                .base("OU=CMMPBDOs")
                .where(Constants.LdapField.OBJECT_CLASS).is("group").and("mail").is(pSMTP);

        List<CMMPExchangeLdapGroup> _result = ldapTemplate.find(_query, CMMPExchangeLdapGroup.class);

        if ( !CollectionUtils.isEmpty(_result) ) {
            _group = _result.get(0);
        }

        return _group;
    }


    public CMMPExchangeLdapUser dipUserBySMTP(@NotNull String pSMTP) {

        String _logMessage = Constants.Logging.ENTERING + LogUtils.getCurrentClassName() + "." + LogUtils.getCurrentMethodName();
        logger.log(Level.TRACE, _logMessage);

        CMMPExchangeLdapUser _user = null;

        logger.log(Level.INFO, "Trying to fetch CMMP user where mail = %s", pSMTP);

        LdapQuery _query = LdapQueryBuilder.query()
                .base("OU=CMMPBDOs")
                .where(Constants.LdapField.OBJECT_CLASS).is("user").and(Constants.LdapField.MAIL).is(pSMTP);

        logger.log(Level.DEBUG, String.format(Constants.Logging.LDAP_QUERY_DEBUG, _query.base(), _query.filter()));

        List<CMMPExchangeLdapUser> _result = ldapTemplate.find(_query, CMMPExchangeLdapUser.class);

        if ( !CollectionUtils.isEmpty(_result) ) {
            _user = _result.get(0);
        }

        return _user;
    }


    public List<CMMPExchangeLdapUser> getAllUserUnderOU(@NotNull String pOU) {

        String _logMessage = Constants.Logging.ENTERING + LogUtils.getCurrentClassName() + "." + LogUtils.getCurrentMethodName();
        logger.log(Level.TRACE, _logMessage);

        return this.getLastModifiedUserUnderOU(pOU, Instant.EPOCH, sourcePageSize, sourcePageDelayMs);
    }

    public List<CMMPExchangeLdapUser> getAllUserUnderOU(@NotNull String pOU, int pageSize, long pageDelayMs) {

        String _logMessage = Constants.Logging.ENTERING + LogUtils.getCurrentClassName() + "." + LogUtils.getCurrentMethodName();
        logger.log(Level.TRACE, _logMessage);

        return this.getLastModifiedUserUnderOU(pOU, Instant.EPOCH, pageSize, pageDelayMs);
    }


    /**
     * Get all user objects under the given OU and modified since the given timestamp
     *
     * @param pOU
     * @param pLastSyncTime
     * @return
     */
    public List<CMMPExchangeLdapUser> getLastModifiedUserUnderOU(@NotNull String pOU, @NotNull Instant pLastSyncTime) {
        return this.getLastModifiedUserUnderOU(pOU, pLastSyncTime, sourcePageSize, sourcePageDelayMs);
    }

    public List<CMMPExchangeLdapUser> getLastModifiedUserUnderOU(
            @NotNull String pOU, @NotNull Instant pLastSyncTime, int pageSize, long pageDelayMs) {

        String _logMessage = Constants.Logging.ENTERING + LogUtils.getCurrentClassName() + "." + LogUtils.getCurrentMethodName();
        logger.log(Level.TRACE, _logMessage);

        // Define your target timestamp
        String formattedTime = LdapTimeUtils.toAdGeneralizedTime(pLastSyncTime);

        _logMessage = String.format("Trying to fetch CMMP users under OU %s and modified time after %s (pageSize=%d, pageDelayMs=%d)",
                LogUtils.sanitize(pOU), formattedTime, pageSize, pageDelayMs);
        logger.log(Level.INFO, _logMessage);

        LdapQuery _query = LdapQueryBuilder.query()
                .base(pOU)
                .where(Constants.LdapField.OBJECT_CLASS).is("user").and(Constants.LdapField.WHEN_CHANGED).gte(formattedTime);

        _logMessage = String.format("LDAP Base DN: %s, filter: %s", _query.base(), _query.filter());
        logger.log(Level.DEBUG, _logMessage);

        List<CMMPExchangeLdapUser> _result = LdapPagingUtils.findAllPaged(
            ldapTemplate, _query, CMMPExchangeLdapUser.class, pageSize, pageDelayMs
        );

        if ( logger.isTraceEnabled() ) {
            int i = 0;
            for ( CMMPExchangeLdapUser _user : _result ) {
                logger.trace("{} dn='{}', mail='{}'", i++,
                        LogUtils.sanitize(_user.getDn()), LogUtils.sanitize(_user.getMail()));
            }
        }

        _logMessage = String.format("%05d users have been fetched from CMMP", _result.size());
        logger.log(Level.INFO, _logMessage);

        return _result;
    }


    /**
     * Get all group objects under the given OU and modified since the given timestamp
     *
     * @param pOU
     * @return
     */
    public List<CMMPExchangeLdapGroup> getAllGroupUnderOU(@NotNull String pOU) {

        logger.log(Level.TRACE, Constants.Logging.ENTERING + LogUtils.getCurrentClassName() + "." + LogUtils.getCurrentMethodName());

        // Find all modified group since 1970-01-01
        return this.getLastModifiedGroupUnderOU(pOU, Instant.EPOCH, sourcePageSize, sourcePageDelayMs);
    }

    public List<CMMPExchangeLdapGroup> getAllGroupUnderOU(@NotNull String pOU, int pageSize, long pageDelayMs) {

        logger.log(Level.TRACE, Constants.Logging.ENTERING + LogUtils.getCurrentClassName() + "." + LogUtils.getCurrentMethodName());

        // Find all modified group since 1970-01-01
        return this.getLastModifiedGroupUnderOU(pOU, Instant.EPOCH, pageSize, pageDelayMs);
    }


    /**
     * Get all group objects under the given OU and modified since the given timestamp
     *
     * @param pOU
     * @param pLastSyncTime
     * @return
     */
    public List<CMMPExchangeLdapGroup> getLastModifiedGroupUnderOU(@NotNull String pOU, @NotNull Instant pLastSyncTime) {
        return this.getLastModifiedGroupUnderOU(pOU, pLastSyncTime, sourcePageSize, sourcePageDelayMs);
    }

    public List<CMMPExchangeLdapGroup> getLastModifiedGroupUnderOU(
            @NotNull String pOU, @NotNull Instant pLastSyncTime, int pageSize, long pageDelayMs) {

        logEntering();

        // Define your target timestamp
        String formattedTime = LdapTimeUtils.toAdGeneralizedTime(pLastSyncTime);

        String _logMessage = String.format("Trying to fetch CMMP group under OU %s and modified time after %s (pageSize=%d, pageDelayMs=%d)",
                LogUtils.sanitize(pOU), formattedTime, pageSize, pageDelayMs);
        logger.log(Level.INFO, _logMessage);

        LdapQuery _query = LdapQueryBuilder.query()
                .base(pOU)
                .where(Constants.LdapField.OBJECT_CLASS).is("group").and(Constants.LdapField.WHEN_CHANGED).gte(formattedTime);

        _logMessage = String.format("LDAP Base DN: %s, filter: %s", _query.base(), _query.filter());
        logger.log(Level.DEBUG, _logMessage);

        List<CMMPExchangeLdapGroup> _result = LdapPagingUtils.findAllPaged(
            ldapTemplate, _query, CMMPExchangeLdapGroup.class, pageSize, pageDelayMs
        );

        if ( logger.isTraceEnabled() ) {
            int i = 0;
            for ( CMMPExchangeLdapGroup _group : _result ) {
                logger.trace("{} dn='{}', mail='{}'", i++,
                        LogUtils.sanitize(_group.getDn()), LogUtils.sanitize(_group.getMail()));
            }
        }

        _logMessage = String.format("%05d groups have been fetched from CMMP", _result.size());
        logger.log(Level.INFO, _logMessage);
        return _result;
    }

    /**
     * Performs a lightweight ad-hoc LDAP lookup on a single entry DN (requesting only the {@code mail}
     * attribute) after stripping the configured source base DN if present.
     *
     * @param fullOrRelativeDn full DN from AD {@code member} attribute (or relative DN)
     * @return trimmed {@code mail} attribute value, or {@code null} if not found / outside base / no mail
     */
    public String lookupMailByDn(String fullOrRelativeDn) {
        if (StringUtils.isBlank(fullOrRelativeDn)) {
            return null;
        }

        LdapName relativeDn;
        try {
            LdapName parsed = LdapUtils.newLdapName(fullOrRelativeDn.trim());
            relativeDn = stripBaseDn(parsed);
            if (relativeDn == null) {
                logger.debug("Skipping ad-hoc source LDAP lookup for DN outside configured base: '{}'",
                        LogUtils.sanitize(fullOrRelativeDn));
                return null;
            }
        } catch (Exception e) {
            logger.warn("Invalid DN syntax during ad-hoc source LDAP lookup '{}': {}",
                    LogUtils.sanitize(fullOrRelativeDn), e.getMessage());
            return null;
        }

        long startMs = System.currentTimeMillis();
        try {
            logger.debug("Ad-hoc source LDAP lookup: fullDn='{}' -> relativeDn='{}' (returningAttributes=[mail])",
                    LogUtils.sanitize(fullOrRelativeDn), LogUtils.sanitize(relativeDn));
            String mail = ldapTemplate.lookup(
                    relativeDn,
                    new String[]{Constants.LdapField.MAIL},
                    (ContextMapper<String>) ctx -> ((DirContextOperations) ctx).getStringAttribute(Constants.LdapField.MAIL)
            );
            String trimmed = StringUtils.trimToNull(mail);
            logger.debug("Ad-hoc source LDAP lookup result for relativeDn='{}': mail='{}' ({} ms)",
                    LogUtils.sanitize(relativeDn), LogUtils.sanitize(trimmed), System.currentTimeMillis() - startMs);
            return trimmed;
        } catch (NameNotFoundException e) {
            logger.debug("Ad-hoc source LDAP lookup found no entry at relative DN '{}' ({} ms)",
                    LogUtils.sanitize(relativeDn), System.currentTimeMillis() - startMs);
            return null;
        } catch (Exception e) {
            logger.warn("Ad-hoc source LDAP lookup failed for DN '{}': {}",
                    LogUtils.sanitize(relativeDn), e.getMessage());
            return null;
        }
    }

    /**
     * Strips the configured source LDAP base DN from {@code targetDn} so it can be queried
     * relative to {@code cmmpLdapTemplate}'s base context.
     */
    LdapName stripBaseDn(LdapName targetDn) {
        LdapName base = resolveSourceBaseDn();
        if (base == null || base.isEmpty()) {
            return targetDn;
        }
        if (targetDn.startsWith(base)) {
            return LdapUtils.removeFirst(targetDn, base);
        }
        // If the DN still contains a DC component that doesn't match our base, it belongs to another domain
        if (targetDn.size() > 0 && "DC".equalsIgnoreCase(targetDn.getRdn(0).getType())) {
            return null;
        }
        // Otherwise treat as already relative to base
        return targetDn;
    }

    private LdapName resolveSourceBaseDn() {
        if (StringUtils.isNotBlank(cmmpBaseDn)) {
            return LdapUtils.newLdapName(cmmpBaseDn);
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

    /**
     * Lightweight paged query that fetches ONLY {@code distinguishedName} and {@code mail}
     * for entries of the given {@code objectClass} (e.g. {@code "user"} or {@code "group"})
     * that have a {@code mail} attribute present.
     *
     * <p>Used exclusively by {@link CMMPCacheService#initDN2SMTP()} so full group sync does not
     * transfer binary certificates or large {@code member} lists across 700k+ entries just to build
     * the DN-to-SMTP lookup map.
     *
     * @return map of lowercase {@code distinguishedName} -> lowercase {@code mail}
     */
    public java.util.Map<String, String> fetchDnToMailMapUnderOU(
            @NotNull String pOU, @NotNull String objectClass, int pageSize, long pageDelayMs) {
        logEntering();
        long startMs = System.currentTimeMillis();

        logger.info("Fetching lightweight DN->mail map under OU '{}' for objectClass='{}' (pageSize={}, pageDelayMs={})",
                LogUtils.sanitize(pOU), LogUtils.sanitize(objectClass), pageSize, pageDelayMs);

        LdapQuery query = LdapQueryBuilder.query()
                .base(pOU)
                .attributes(Constants.LdapField.DISTINGUISHED_NAME, Constants.LdapField.MAIL)
                .where(Constants.LdapField.OBJECT_CLASS).is(objectClass)
                .and(Constants.LdapField.MAIL).isPresent();

        logger.debug("LDAP Base DN: {}, filter: {}, returningAttributes=[distinguishedName, mail]",
                LogUtils.sanitize(query.base()), query.filter());

        List<java.util.Map.Entry<String, String>> entries = LdapPagingUtils.findAllPaged(
                ldapTemplate,
                query,
                (ContextMapper<java.util.Map.Entry<String, String>>) ctx -> {
                    DirContextOperations ops = (DirContextOperations) ctx;
                    String dn = StringUtils.trimToNull(ops.getStringAttribute(Constants.LdapField.DISTINGUISHED_NAME));
                    String mail = StringUtils.trimToNull(ops.getStringAttribute(Constants.LdapField.MAIL));
                    if (dn == null || mail == null) {
                        return null;
                    }
                    return java.util.Map.entry(
                            dn.toLowerCase(java.util.Locale.ROOT),
                            mail.toLowerCase(java.util.Locale.ROOT)
                    );
                },
                "DN2Mail(" + objectClass + ")",
                pageSize,
                pageDelayMs
        );

        java.util.Map<String, String> dnToMail = new java.util.HashMap<>(entries.size());
        for (java.util.Map.Entry<String, String> entry : entries) {
            dnToMail.put(entry.getKey(), entry.getValue());
        }

        logger.info("Fetched {} lightweight DN->mail entries for objectClass='{}' under '{}' in {} ms",
                dnToMail.size(), LogUtils.sanitize(objectClass), LogUtils.sanitize(pOU),
                System.currentTimeMillis() - startMs);
        return dnToMail;
    }

    private void logEntering() {
        logger.log(Level.TRACE, Constants.Logging.ENTERING + LogUtils.getCurrentClassName() + "." + LogUtils.getCurrentMethodName());
    }

}
