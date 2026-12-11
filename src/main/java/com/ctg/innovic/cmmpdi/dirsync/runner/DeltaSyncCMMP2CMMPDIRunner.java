package com.ctg.innovic.cmmpdi.dirsync.runner;

import com.ctg.innovic.cmmpdi.dirsync.config.PropertiesCmmpSync;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPExchangeLdapGroup;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPExchangeLdapUser;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPCacheService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapCacheService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapGroupService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapUserService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPLdapQueryService;
import com.ctg.innovic.cmmpdi.dirsync.utils.Constants;
import com.ctg.innovic.cmmpdi.dirsync.utils.DataSyncManager;
import com.ctg.innovic.cmmpdi.dirsync.utils.LogUtils;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

@Component
public class DeltaSyncCMMP2CMMPDIRunner implements ApplicationRunner {

    private static Logger logger = LogManager.getLogger(DeltaSyncCMMP2CMMPDIRunner.class);

    private final DataSyncManager dataSyncManager;
    private final PropertiesCmmpSync propertiesCmmpSync;
    private final CMMPLdapQueryService cmmpLdapQueryService;
    private final CMMPDILdapUserService cmmpdiLdapUserService;
    private final CMMPDILdapGroupService cmmpdiLdapGroupService;
    private final CMMPDILdapCacheService cmmpdiLdapCacheService;
    private final CMMPCacheService exchangeCacheService;

    public DeltaSyncCMMP2CMMPDIRunner(
            DataSyncManager dataSyncManager,
            PropertiesCmmpSync propertiesCmmpSync,
            CMMPLdapQueryService cmmpLdapQueryService,
            CMMPDILdapUserService cmmpdiLdapUserService,
            CMMPDILdapGroupService cmmpdiLdapGroupService,
            CMMPDILdapCacheService cmmpdiLdapCacheService,
            CMMPCacheService exchangeCacheService) {
        this.dataSyncManager = dataSyncManager;
        this.propertiesCmmpSync = propertiesCmmpSync;
        this.cmmpLdapQueryService = cmmpLdapQueryService;
        this.cmmpdiLdapUserService = cmmpdiLdapUserService;
        this.cmmpdiLdapGroupService = cmmpdiLdapGroupService;
        this.cmmpdiLdapCacheService = cmmpdiLdapCacheService;
        this.exchangeCacheService = exchangeCacheService;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {

        if ( args.containsOption(Constants.SyncArg.DELTA.getValue()) ) {

            long startMs = System.currentTimeMillis();
            Instant syncStartTime = Instant.now();
            logger.log(Level.INFO, "Start running delta directory sync to CMMP-DI");

            Instant _lastDataSyncTime = dataSyncManager.getLastSyncTime();
            logger.log(Level.INFO, String.format("Last delta sync time up to %s", DataSyncManager.getLogFormat(_lastDataSyncTime)));
            logger.debug("Delta sync configured base OUs: {}", propertiesCmmpSync.getBases().size());

            // Pre-load CMMP-DI and Exchange lookup caches required for upserts and group member translation
            cmmpdiLdapCacheService.initCMMPDIBDO();
            exchangeCacheService.initDN2SMTP();

            int usersSynced = 0;
            int groupsSynced = 0;
            int failed = 0;

            for (String _ou : propertiesCmmpSync.getBases() ) {

                String _userOU = "OU=Users," + _ou;
                logger.debug("Scanning delta users under OU '{}' since {}", LogUtils.sanitize(_userOU), _lastDataSyncTime);

                List<CMMPExchangeLdapUser> _exUsers
                        = cmmpLdapQueryService.getLastModifiedUserUnderOU(_userOU, _lastDataSyncTime);
                logger.debug("Delta user query under '{}' returned {} entries",
                        LogUtils.sanitize(_userOU), _exUsers != null ? _exUsers.size() : 0);

                if (_exUsers != null) {
                    for ( CMMPExchangeLdapUser _exUser : _exUsers ) {
                        try {
                            if (cmmpdiLdapUserService.createOrUpdateCMMPDIUser(_exUser)) {
                                usersSynced++;
                            } else {
                                failed++;
                            }
                        } catch (Exception e) {
                            failed++;
                            logger.error("Delta user sync failed for '{}' (DN='{}'): {}",
                                    LogUtils.sanitize(_exUser.getMail()), LogUtils.sanitize(_exUser.getDn()), e.getMessage(), e);
                        }
                    }
                }
            }

            for (String _ou : propertiesCmmpSync.getBases() ) {

                String _groupOU = "OU=Groups," + _ou;
                logger.debug("Scanning delta groups under OU '{}' since {}", LogUtils.sanitize(_groupOU), _lastDataSyncTime);

                List<CMMPExchangeLdapGroup> _exGroups
                        = cmmpLdapQueryService.getLastModifiedGroupUnderOU(_groupOU, _lastDataSyncTime);
                logger.debug("Delta group query under '{}' returned {} entries",
                        LogUtils.sanitize(_groupOU), _exGroups != null ? _exGroups.size() : 0);

                if (_exGroups != null) {
                    for ( CMMPExchangeLdapGroup _exGroup : _exGroups ) {
                        try {
                            if (cmmpdiLdapGroupService.createOrUpdateCMMPDIGroup(_exGroup)) {
                                groupsSynced++;
                            } else {
                                failed++;
                            }
                        } catch (Exception e) {
                            failed++;
                            logger.error("Delta group sync failed for '{}' (DN='{}'): {}",
                                    LogUtils.sanitize(_exGroup.getMail()), LogUtils.sanitize(_exGroup.getDn()), e.getMessage(), e);
                        }
                    }
                }
            }

            if (failed == 0) {
                dataSyncManager.saveLastSyncTime(syncStartTime);
                logger.debug("Persisted delta sync timestamp {} in {} ms",
                        syncStartTime, System.currentTimeMillis() - startMs);
            } else {
                logger.warn("Skipping delta sync watermark update because {} operation(s) failed; will retry on next run.", failed);
            }

            logger.info("Completed delta directory sync: usersSynced={}, groupsSynced={}, failed={}, elapsedMs={}",
                    usersSynced, groupsSynced, failed, System.currentTimeMillis() - startMs);
        }
    }
}
