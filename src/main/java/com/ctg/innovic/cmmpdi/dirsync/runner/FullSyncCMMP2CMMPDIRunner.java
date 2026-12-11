package com.ctg.innovic.cmmpdi.dirsync.runner;

import com.ctg.innovic.cmmpdi.dirsync.config.PropertiesCmmpSync;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapGroup;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPExchangeLdapGroup;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPExchangeLdapUser;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.*;
import com.ctg.innovic.cmmpdi.dirsync.utils.Constants;
import com.ctg.innovic.cmmpdi.dirsync.utils.DataSyncManager;
import com.ctg.innovic.cmmpdi.dirsync.utils.LogUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Spring Boot {@link ApplicationRunner} that performs full directory synchronization from
 * CMMP Exchange AD to CMMP-DI LDAP.
 *
 * <p>Activated by CLI arguments:
 * <ul>
 *   <li>{@code --full-user}: Scans each configured OU under {@code cmmp.bases}, compares Exchange
 *       users against CMMP-DI {@code inetOrgPerson} entries by normalized lowercase SMTP, and
 *       creates missing users or updates existing ones (when {@code extensionAttribute3} is 0..3).</li>
 *   <li>{@code --full-group}: Scans each configured OU for groups and creates groups that exist
 *       in Exchange only.</li>
 * </ul>
 */
@Component
public class FullSyncCMMP2CMMPDIRunner implements ApplicationRunner {

    private static Logger logger = LogManager.getLogger(FullSyncCMMP2CMMPDIRunner.class);
    private static final int ACTION_EXISTS_IN_EX_ONLY = 1;
    private static final int ACTION_BOTH_EXISTS = 2;
    private static final int ACTION_EXISTS_IN_NL_ONLY = 3;

    //private final DataSyncManager dataSyncManager;
    private final PropertiesCmmpSync propertiesCmmpSync;
    private final CMMPCacheService exchangeCacheService;
    private final CMMPLdapQueryService exchangeLdapQueryService;
    private final CMMPDILdapUserService ningtonLdapUserService;
    private final CMMPDILdapGroupService ningtonLdapGroupService;
    private final CMMPDILdapCacheService cmmpdiLdapCacheService;
    private final String cmmpdiBDOBaseOU;
    private final String cmmpBDOBaseOU;

    public FullSyncCMMP2CMMPDIRunner(
            //DataSyncManager dataSyncManager,
            PropertiesCmmpSync propertiesCmmpSync,
            CMMPCacheService exchangeCacheService,
            CMMPLdapQueryService exchangeLdapQueryService,
            CMMPDILdapUserService ningtonLdapUserService,
            CMMPDILdapGroupService ningtonLdapGroupService,
            CMMPDILdapCacheService cmmpdiLdapCacheService,
            @Value("${cmmpdi.bdo.baseOU}") String cmmpdiBDOBaseOU,
            @Value("${cmmp.bdo.baseOU}") String cmmpBDOBaseOU) {
        //this.dataSyncManager = dataSyncManager;
        this.propertiesCmmpSync = propertiesCmmpSync;
        this.exchangeCacheService = exchangeCacheService;
        this.exchangeLdapQueryService = exchangeLdapQueryService;
        this.ningtonLdapUserService = ningtonLdapUserService;
        this.ningtonLdapGroupService = ningtonLdapGroupService;
        this.cmmpdiLdapCacheService = cmmpdiLdapCacheService;
        this.cmmpdiBDOBaseOU = cmmpdiBDOBaseOU;
        this.cmmpBDOBaseOU = cmmpBDOBaseOU;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {

        if ( args.containsOption(Constants.SyncArg.FULL_USER.getValue()) ) {

            long startMs = System.currentTimeMillis();
            String _logMessage = "Start running full directory sync (user) to CMMP-DI";
            logger.log(Level.INFO, _logMessage);
            logger.debug("Full user sync configured base OUs: {}", propertiesCmmpSync.getBases().size());

            /*
             * Step 1: Pre-load all existing CMMP-DI BDO users and groups into memory
             * (keyed by lowercase SMTP) so create/update/collision checks avoid
             * per-user LDAP round-trips.
             */
            cmmpdiLdapCacheService.initCMMPDIBDO();

            int totalScanned = 0;
            int totalCreated = 0;
            int totalUpdated = 0;
            int totalDeleted = 0;
            int totalFailed = 0;

            /*
             * Step 2: Iterate over each configured BDO base OU (e.g. OU=UATBDOD,OU=CMMPBDOs)
             * and synchronize its Users sub-tree into the corresponding CMMP-DI OU.
             */
            for (String _ou : propertiesCmmpSync.getBases() ) {

                // Source Exchange users live under OU=Users,<base>; target CMMP-DI uses OU=User,...
                String _userOU = "OU=Users," + _ou;
                String _cmmpDIUserOU = convertDnFromCMMP2CMMPDI(_userOU);

                _logMessage
                        = String.format(
                                "Scanning CMMP OU = %s and baseOU = %s, " +
                                "prepare to write to CMMPDI OU = %s and baseOU = %s",
                                LogUtils.sanitize(_userOU), LogUtils.sanitize(cmmpBDOBaseOU),
                                LogUtils.sanitize(_cmmpDIUserOU), LogUtils.sanitize(cmmpdiBDOBaseOU));
                logger.log(Level.INFO, _logMessage);

                // Step 2a: Fetch all users from both directories using paged LDAP search.
                // If the target CMMP-DI OU does not exist yet, getAllUserUnderParamOU auto-creates it.
                List<CMMPExchangeLdapUser> _exUsers = exchangeLdapQueryService.getAllUserUnderOU(_userOU);
                List<CMMPDILdapUser> _ningtonUsers = ningtonLdapUserService.getAllUserUnderParamOU(_cmmpDIUserOU);
                logger.debug("Fetched users for OU '{}': exchangeCount={}, cmmpdiCount={}",
                        LogUtils.sanitize(_userOU), _exUsers.size(), _ningtonUsers.size());

                int ouCreated = 0;
                int ouUpdated = 0;
                int ouDeleted = 0;
                int ouFailed = 0;

                // Step 2b: Create users present in Exchange but absent from this CMMP-DI OU.
                // Note: createOrUpdateCMMPDIUser also checks the global SMTP cache to handle
                // cross-OU existence and group-SMTP collisions.
                Set<String> _onlyExistsInExSMTPSet = this.findDiffInUserSets(_exUsers, _ningtonUsers, ACTION_EXISTS_IN_EX_ONLY);
                logger.debug("{} records found to exist in Exchange only (create candidates) for OU '{}'",
                        _onlyExistsInExSMTPSet.size(), LogUtils.sanitize(_userOU));

                for ( CMMPExchangeLdapUser _eachUser : _exUsers ) {

                    String _userSmtp = StringUtils.trimToEmpty(_eachUser.getMail()).toLowerCase(Locale.ROOT);

                    if ( _onlyExistsInExSMTPSet.contains( _userSmtp ) ) {

                        logger.debug("Creating mail contact smtp='{}' under OU '{}'",
                                LogUtils.sanitize(_userSmtp), LogUtils.sanitize(_cmmpDIUserOU));

                        try {
                            if (ningtonLdapUserService.createOrUpdateCMMPDIUser(_eachUser)) {
                                ouCreated++;
                            } else {
                                ouFailed++;
                            }
                        } catch (Exception e) {
                            // Isolate per-user failures so one bad entry does not abort the OU/run.
                            ouFailed++;
                            logger.error("Failed to create user {} (DN={}): {}",
                                    LogUtils.sanitize(_userSmtp), LogUtils.sanitize(_eachUser.getDn()), e.getMessage(), e);
                        }
                    }
                }

                // Step 2c: Update users present in both Exchange and this CMMP-DI OU.
                // Only entries with extensionAttribute3 in [0..3] are modified; >= 4 are DI-native.
                Set<String> _bothExistSMTPSet = this.findDiffInUserSets(_exUsers, _ningtonUsers, ACTION_BOTH_EXISTS);
                logger.debug("{} records found to exist in both Exchange and CMMP-DI (update candidates) for OU '{}'",
                        _bothExistSMTPSet.size(), LogUtils.sanitize(_userOU));

                for ( CMMPExchangeLdapUser _eachUser : _exUsers ) {

                    String _userSmtp = StringUtils.trimToEmpty(_eachUser.getMail()).toLowerCase(Locale.ROOT);

                    if ( _bothExistSMTPSet.contains( _userSmtp ) ) {
                        logger.debug("Evaluating update for user smtp='{}' under OU '{}'",
                                LogUtils.sanitize(_userSmtp), LogUtils.sanitize(_cmmpDIUserOU));
                        try {
                            if (ningtonLdapUserService.createOrUpdateCMMPDIUser(_eachUser)) {
                                ouUpdated++;
                            } else {
                                ouFailed++;
                            }
                        } catch (Exception e) {
                            ouFailed++;
                            logger.error("Failed to update user {} (DN={}): {}",
                                    LogUtils.sanitize(_userSmtp), LogUtils.sanitize(_eachUser.getDn()), e.getMessage(), e);
                        }
                    }
                }

                // Step 2d: Delete CMMP-DI users whose SMTP no longer exists in source Exchange OU.
                // Outage guard: if source returns 0 users while CMMP-DI is non-empty, skip deletion.
                // DI-native accounts (extensionAttribute3 outside [0..3]) are always preserved.
                if (_exUsers.isEmpty() && !_ningtonUsers.isEmpty()) {
                    logger.error("Outage guard triggered for OU '{}': source Exchange returned 0 users while CMMP-DI has {} users; skipping deletion.",
                            LogUtils.sanitize(_userOU), _ningtonUsers.size());
                } else {
                    Set<String> _onlyExistsInNLSMTPSet = this.findDiffInUserSets(_exUsers, _ningtonUsers, ACTION_EXISTS_IN_NL_ONLY);
                    logger.debug("{} records found to exist in CMMP-DI only (delete candidates) for OU '{}'",
                            _onlyExistsInNLSMTPSet.size(), LogUtils.sanitize(_userOU));

                    for ( CMMPDILdapUser _eachUser : _ningtonUsers ) {
                        String _userSmtp = StringUtils.trimToEmpty(_eachUser.getEmail()).toLowerCase(Locale.ROOT);
                        if ( _onlyExistsInNLSMTPSet.contains( _userSmtp ) ) {
                            if (!isManagedExchangeSyncUser(_eachUser)) {
                                logger.debug("Preserving DI-native user smtp='{}' (DN='{}', extensionAttribute3='{}')",
                                        LogUtils.sanitize(_userSmtp),
                                        LogUtils.sanitize(_eachUser.getDn()),
                                        LogUtils.sanitize(_eachUser.getExtensionAttribute3()));
                                continue;
                            }
                            logger.debug("Deleting CMMP-DI user smtp='{}' (DN='{}') absent from Exchange OU '{}'",
                                    LogUtils.sanitize(_userSmtp),
                                    LogUtils.sanitize(_eachUser.getDn()),
                                    LogUtils.sanitize(_userOU));
                            try {
                                if (ningtonLdapUserService.deleteCMMPDIBDOUser(_eachUser)) {
                                    ouDeleted++;
                                } else {
                                    ouFailed++;
                                }
                            } catch (Exception e) {
                                ouFailed++;
                                logger.error("Failed to delete user {} (DN={}): {}",
                                        LogUtils.sanitize(_userSmtp), LogUtils.sanitize(_eachUser.getDn()), e.getMessage(), e);
                            }
                        }
                    }
                }

                totalScanned += _exUsers.size();
                totalCreated += ouCreated;
                totalUpdated += ouUpdated;
                totalDeleted += ouDeleted;
                totalFailed += ouFailed;

                logger.info("Finished OU {}: scanned={}, created={}, updated={}, deleted={}, failed={}",
                        LogUtils.sanitize(_userOU), _exUsers.size(), ouCreated, ouUpdated, ouDeleted, ouFailed);
            }

            logger.info("Completed full directory sync (user): totalScanned={}, totalCreated={}, totalUpdated={}, totalDeleted={}, totalFailed={}, elapsedMs={}",
                    totalScanned, totalCreated, totalUpdated, totalDeleted, totalFailed, System.currentTimeMillis() - startMs);
        }


        if ( args.containsOption(Constants.SyncArg.FULL_GROUP.getValue()) ) {

            long startMs = System.currentTimeMillis();
            String _logMessage = "Start running full directory sync (group) to CMMP-DI";
            logger.log(Level.INFO, _logMessage);
            logger.debug("Full group sync configured base OUs: {}", propertiesCmmpSync.getBases().size());

            /*
             * Step 1: Pre-load CMMP-DI BDO users/groups (SMTP -> target DN) and
             * Exchange users/groups (source DN -> SMTP) for 2-hop member translation.
             */
            cmmpdiLdapCacheService.initCMMPDIBDO();
            this.exchangeCacheService.initDN2SMTP();

            int totalScanned = 0;
            int totalCreated = 0;
            int totalUpdated = 0;
            int totalDeleted = 0;
            int totalFailed = 0;

            List<CMMPExchangeLdapGroup> allExchangeGroupsForPass2 = new ArrayList<>();
            Set<String> newlyCreatedGroupSmtps = new LinkedHashSet<>();

            /*
             * Pass 1: Per OU, delete groups removed from Exchange and create missing groups
             * (registering each newly created group in cmmpdiLdapCacheService).
             */
            for (String _ou : propertiesCmmpSync.getBases() ) {

                String _groupOU = "OU=Groups," + _ou;
                String _cmmpDIGroupOU = convertDnFromCMMP2CMMPDI(_groupOU);

                _logMessage
                        = String.format(
                        "Scanning CMMP OU = %s and baseOU = %s, " +
                                "prepare to write to CMMPDI OU = %s and baseOU = %s",
                        LogUtils.sanitize(_groupOU), LogUtils.sanitize(cmmpBDOBaseOU),
                        LogUtils.sanitize(_cmmpDIGroupOU), LogUtils.sanitize(cmmpdiBDOBaseOU));
                logger.log(Level.INFO, _logMessage);

                List<CMMPExchangeLdapGroup> _exGroups = exchangeLdapQueryService.getAllGroupUnderOU(_groupOU);
                List<CMMPDILdapGroup> _ningtonGroups = ningtonLdapGroupService.getAllGroupUnderParamOU(_cmmpDIGroupOU);
                logger.debug("Fetched groups for OU '{}': exchangeCount={}, cmmpdiCount={}",
                        LogUtils.sanitize(_groupOU), _exGroups.size(), _ningtonGroups.size());

                totalScanned += _exGroups.size();

                int ouCreated = 0;
                int ouDeleted = 0;
                int ouFailed = 0;

                // Pass 1a: Delete CMMP-DI groups no longer present in Exchange OU
                // Outage guard: if source returns 0 groups while CMMP-DI is non-empty, skip deletion.
                if (_exGroups.isEmpty() && !_ningtonGroups.isEmpty()) {
                    logger.error("Outage guard triggered for group OU '{}': source Exchange returned 0 groups while CMMP-DI has {} groups; skipping deletion.",
                            LogUtils.sanitize(_groupOU), _ningtonGroups.size());
                } else {
                    Set<String> _onlyExistsInNLSMTPSet = this.findDiffInGroupSets(_exGroups, _ningtonGroups, ACTION_EXISTS_IN_NL_ONLY);
                    logger.debug("{} group records found to exist in CMMP-DI only (delete candidates) for OU '{}'",
                            _onlyExistsInNLSMTPSet.size(), LogUtils.sanitize(_groupOU));

                    for ( CMMPDILdapGroup _eachGroup : _ningtonGroups ) {
                        String _groupSmtp = StringUtils.trimToEmpty(_eachGroup.getEmail()).toLowerCase(Locale.ROOT);
                        if ( _onlyExistsInNLSMTPSet.contains( _groupSmtp ) ) {
                            logger.debug("Deleting CMMP-DI group smtp='{}' (DN='{}') absent from Exchange OU '{}'",
                                    LogUtils.sanitize(_groupSmtp), LogUtils.sanitize(_eachGroup.getDn()), LogUtils.sanitize(_groupOU));
                            try {
                                if (this.ningtonLdapGroupService.deleteCMMPDIBDOGroup(_eachGroup)) {
                                    ouDeleted++;
                                } else {
                                    ouFailed++;
                                }
                            } catch (Exception e) {
                                ouFailed++;
                                logger.error("Failed to delete group {} (DN={}): {}",
                                        LogUtils.sanitize(_groupSmtp), LogUtils.sanitize(_eachGroup.getDn()), e.getMessage(), e);
                            }
                        }
                    }
                }

                // Pass 1b: Create groups present in Exchange only
                Set<String> _onlyExistsInExSMTPSet = this.findDiffInGroupSets(_exGroups, _ningtonGroups, ACTION_EXISTS_IN_EX_ONLY);
                logger.debug("{} group records found to exist in Exchange only (create candidates) for OU '{}'",
                        _onlyExistsInExSMTPSet.size(), LogUtils.sanitize(_groupOU));

                for ( CMMPExchangeLdapGroup _eachGroup : _exGroups ) {

                    String _groupSmtp = StringUtils.trimToEmpty(_eachGroup.getMail()).toLowerCase(Locale.ROOT);

                    if ( _onlyExistsInExSMTPSet.contains( _groupSmtp ) ) {

                        logger.debug("Creating mail group smtp='{}' under OU '{}'",
                                LogUtils.sanitize(_groupSmtp), LogUtils.sanitize(_cmmpDIGroupOU));

                        try {
                            if (this.ningtonLdapGroupService.createOrUpdateCMMPDIGroup(_eachGroup)) {
                                ouCreated++;
                                newlyCreatedGroupSmtps.add(_groupSmtp);
                            } else {
                                ouFailed++;
                            }
                        } catch (Exception e) {
                            ouFailed++;
                            logger.error("Failed to create group {} (DN={}): {}",
                                    LogUtils.sanitize(_groupSmtp), LogUtils.sanitize(_eachGroup.getDn()), e.getMessage(), e);
                        }
                    }
                }

                allExchangeGroupsForPass2.addAll(_exGroups);
                totalCreated += ouCreated;
                totalDeleted += ouDeleted;
                totalFailed += ouFailed;

                logger.info("Finished Pass 1 for group OU {}: scanned={}, created={}, deleted={}, failed={}",
                        LogUtils.sanitize(_groupOU), _exGroups.size(), ouCreated, ouDeleted, ouFailed);
            }

            /*
             * Pass 2: Now that all new groups exist in cmmpdiLdapCacheService, sync attributes
             * and memberships for all Exchange groups (resolving nested group-in-group members).
             */
            logger.debug("Starting Pass 2 (attribute & nested membership sync) for {} Exchange group(s)",
                    allExchangeGroupsForPass2.size());

            for ( CMMPExchangeLdapGroup _eachGroup : allExchangeGroupsForPass2 ) {
                String _groupSmtp = StringUtils.trimToEmpty(_eachGroup.getMail()).toLowerCase(Locale.ROOT);
                if ( _groupSmtp.isEmpty() ) {
                    continue;
                }
                boolean wasCreatedInPass1 = newlyCreatedGroupSmtps.contains(_groupSmtp);
                try {
                    if (this.ningtonLdapGroupService.createOrUpdateCMMPDIGroup(_eachGroup)) {
                        if (!wasCreatedInPass1) {
                            totalUpdated++;
                        }
                    } else {
                        totalFailed++;
                    }
                } catch (Exception e) {
                    totalFailed++;
                    logger.error("Failed to update group {} (DN={}) in Pass 2: {}",
                            LogUtils.sanitize(_groupSmtp), LogUtils.sanitize(_eachGroup.getDn()), e.getMessage(), e);
                }
            }

            logger.info("Completed full directory sync (group): totalScanned={}, totalCreated={}, totalUpdated={}, totalDeleted={}, totalFailed={}, elapsedMs={}",
                    totalScanned, totalCreated, totalUpdated, totalDeleted, totalFailed, System.currentTimeMillis() - startMs);
        }
    }


    private Set<String> findDiffInUserSets(List<CMMPExchangeLdapUser> pExUsers, List<CMMPDILdapUser> pNingtonUsers, int pAction) {

        Set<String> _exSet = new LinkedHashSet<>();
        Set<String> _ntSet = new LinkedHashSet<>();

        for ( CMMPExchangeLdapUser _exUser : pExUsers ) {

            String _buffer = StringUtils.trimToEmpty(_exUser.getMail()).toLowerCase(Locale.ROOT);
            if (StringUtils.isNotEmpty(_buffer)) {
                _exSet.add(_buffer);
            }
        }

        for ( CMMPDILdapUser _ntUser : pNingtonUsers ) {

            String _buffer = StringUtils.trimToEmpty(_ntUser.getEmail()).toLowerCase(Locale.ROOT);
            if (StringUtils.isNotEmpty(_buffer)) {
                _ntSet.add(_buffer);
            }
        }

        if ( pAction == ACTION_EXISTS_IN_EX_ONLY ) {
            Set<String> diffSet = new LinkedHashSet<>(_exSet);
            diffSet.removeAll(_ntSet);
            return diffSet;
        }
        else if ( pAction == ACTION_EXISTS_IN_NL_ONLY ) {
            Set<String> diffSet = new LinkedHashSet<>(_ntSet);
            diffSet.removeAll(_exSet);
            return diffSet;
        }
        else if ( pAction == ACTION_BOTH_EXISTS ) {
            Set<String> intersectionSet = new LinkedHashSet<>(_ntSet);
            intersectionSet.retainAll(_exSet);
            return intersectionSet;
        }

        return new LinkedHashSet<>();
    }


    private Set<String> findDiffInGroupSets(List<CMMPExchangeLdapGroup> pExGroups, List<CMMPDILdapGroup> pNingtonGroups, int pAction) {

        Set<String> _exSet = new LinkedHashSet<>();
        Set<String> _ntSet = new LinkedHashSet<>();

        for ( CMMPExchangeLdapGroup _exGroup : pExGroups ) {

            String _buffer = StringUtils.trimToEmpty(_exGroup.getMail()).toLowerCase(Locale.ROOT);
            if (StringUtils.isNotEmpty(_buffer)) {
                _exSet.add(_buffer);
            }
        }

        for ( CMMPDILdapGroup _ntGroup : pNingtonGroups ) {

            String _buffer = StringUtils.trimToEmpty(_ntGroup.getEmail()).toLowerCase(Locale.ROOT);
            if (StringUtils.isNotEmpty(_buffer)) {
                _ntSet.add(_buffer);
            }
        }

        if ( pAction == ACTION_EXISTS_IN_EX_ONLY ) {
            Set<String> diffSet = new LinkedHashSet<>(_exSet);
            diffSet.removeAll(_ntSet);
            return diffSet;
        }
        else if ( pAction == ACTION_EXISTS_IN_NL_ONLY ) {
            Set<String> diffSet = new LinkedHashSet<>(_ntSet);
            diffSet.removeAll(_exSet);
            return diffSet;
        }
        else if ( pAction == ACTION_BOTH_EXISTS ) {
            Set<String> intersectionSet = new LinkedHashSet<>(_ntSet);
            intersectionSet.retainAll(_exSet);
            return intersectionSet;
        }

        return new LinkedHashSet<>();
    }

    /**
     * Returns {@code true} when the CMMP-DI user is managed by Exchange sync
     * ({@code extensionAttribute3} in {@code [0..3]}). Users with {@code >= 4} are DI-native.
     */
    private boolean isManagedExchangeSyncUser(CMMPDILdapUser user) {
        String raw = user.getExtensionAttribute3();
        if (StringUtils.isBlank(raw)) {
            return false;
        }
        try {
            int val = Integer.parseInt(raw.trim());
            return val >= 0 && val <= 3;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /**
     * Translate the source OU path from CMMP format into CMMP-DI format
     *
     * @param source
     * @return
     */
    private String convertDnFromCMMP2CMMPDI(String source) {

        String _buffer = source.replace("OU=CMMPBDOs", "OU=BDO,OU=CMMPDI-BDOs")
                            .replace("OU=Users", "OU=User")
                            .replace("OU=Groups", "OU=Group");

        return _buffer;
    }

}
