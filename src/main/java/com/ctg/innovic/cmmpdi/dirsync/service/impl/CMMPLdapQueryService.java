package com.ctg.innovic.cmmpdi.dirsync.service.impl;

import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPExchangeLdapGroup;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPExchangeLdapUser;
import com.ctg.innovic.cmmpdi.dirsync.service.CMMPLdapService;
import com.ctg.innovic.cmmpdi.dirsync.utils.Constants;
import com.ctg.innovic.cmmpdi.dirsync.utils.DataSyncManager;
import com.ctg.innovic.cmmpdi.dirsync.utils.LdapPagingUtils;
import com.ctg.innovic.cmmpdi.dirsync.utils.LdapTimeUtils;
import com.ctg.innovic.cmmpdi.dirsync.utils.LogUtils;
import com.google.gson.Gson;
import com.unboundid.util.NotNull;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.ldap.core.LdapTemplate;
import org.springframework.ldap.query.LdapQuery;
import org.springframework.ldap.query.LdapQueryBuilder;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

@Service
public class CMMPLdapQueryService implements CMMPLdapService {

    private static final Logger logger = LogManager.getLogger(CMMPLdapQueryService.class);

    //private final ApplicationConfig applicationConfig;
    private final LdapTemplate ldapTemplate;
    private final DataSyncManager dataSyncManager;

    public CMMPLdapQueryService(
            //ApplicationConfig applicationConfig,
            @Qualifier("cmmpLdapTemplate") LdapTemplate ldapTemplate,
            DataSyncManager dataSyncManager) {
        //this.applicationConfig = applicationConfig;
        this.ldapTemplate = ldapTemplate;
        this.dataSyncManager = dataSyncManager;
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

        return this.getLastModifiedUserUnderOU(pOU, Instant.EPOCH);
    }


    /**
     * Get all user objects under the given OU and modified since the given timestamp
     *
     * @param pOU
     * @param pLastSyncTime
     * @return
     */
    public List<CMMPExchangeLdapUser> getLastModifiedUserUnderOU(@NotNull String pOU, @NotNull Instant pLastSyncTime) {

        String _logMessage = Constants.Logging.ENTERING + LogUtils.getCurrentClassName() + "." + LogUtils.getCurrentMethodName();
        logger.log(Level.TRACE, _logMessage);

        // Define your target timestamp
        String formattedTime = LdapTimeUtils.toAdGeneralizedTime(pLastSyncTime);

        _logMessage = String.format("Trying to fetch CMMP users under OU %s and modified time after %s", pOU, formattedTime);
        logger.log(Level.INFO, _logMessage);

        LdapQuery _query = LdapQueryBuilder.query()
                .base(pOU)
                .where(Constants.LdapField.OBJECT_CLASS).is("user").and(Constants.LdapField.WHEN_CHANGED).gte(formattedTime);

        _logMessage = String.format("LDAP Base DN: %s, filter: %s", _query.base(), _query.filter());
        logger.log(Level.DEBUG, _logMessage);

        List<CMMPExchangeLdapUser> _result = LdapPagingUtils.findAllPaged(
            ldapTemplate, _query, CMMPExchangeLdapUser.class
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
        return this.getLastModifiedGroupUnderOU(pOU, Instant.EPOCH);
    }


    /**
     * Get all group objects under the given OU and modified since the given timestamp
     *
     * @param pOU
     * @param pLastSyncTime
     * @return
     */
    public List<CMMPExchangeLdapGroup> getLastModifiedGroupUnderOU(@NotNull String pOU, @NotNull Instant pLastSyncTime) {

        logEntering();

        // Define your target timestamp
        String formattedTime = LdapTimeUtils.toAdGeneralizedTime(pLastSyncTime);

        String _logMessage = String.format("Trying to fetch CMMP group under OU %s and modified time after %s",
                LogUtils.sanitize(pOU), formattedTime);
        logger.log(Level.INFO, _logMessage);

        LdapQuery _query = LdapQueryBuilder.query()
                .base(pOU)
                .where(Constants.LdapField.OBJECT_CLASS).is("group").and(Constants.LdapField.WHEN_CHANGED).gte(formattedTime);

        _logMessage = String.format("LDAP Base DN: %s, filter: %s", _query.base(), _query.filter());
        logger.log(Level.DEBUG, _logMessage);

        List<CMMPExchangeLdapGroup> _result = LdapPagingUtils.findAllPaged(
            ldapTemplate, _query, CMMPExchangeLdapGroup.class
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

    private void logEntering() {
        logger.log(Level.TRACE, Constants.Logging.ENTERING + LogUtils.getCurrentClassName() + "." + LogUtils.getCurrentMethodName());
    }

}
