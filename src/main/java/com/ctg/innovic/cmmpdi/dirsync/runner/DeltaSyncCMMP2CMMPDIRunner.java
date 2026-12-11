package com.ctg.innovic.cmmpdi.dirsync.runner;

import com.ctg.innovic.cmmpdi.dirsync.config.PropertiesCmmpSync;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPExchangeLdapUser;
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

    public DeltaSyncCMMP2CMMPDIRunner(
            DataSyncManager dataSyncManager,
            PropertiesCmmpSync propertiesCmmpSync,
            CMMPLdapQueryService cmmpLdapQueryService,
            CMMPDILdapUserService cmmpdiLdapUserService,
            CMMPDILdapGroupService cmmpdiLdapGroupService) {
        this.dataSyncManager = dataSyncManager;
        this.propertiesCmmpSync = propertiesCmmpSync;
        this.cmmpLdapQueryService = cmmpLdapQueryService;
        this.cmmpdiLdapUserService = cmmpdiLdapUserService;
        this.cmmpdiLdapGroupService = cmmpdiLdapGroupService;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {

        if ( args.containsOption(Constants.SyncArg.DELTA.getValue()) ) {

            long startMs = System.currentTimeMillis();
            logger.log(Level.INFO, "Start running delta directory sync to CMMP-DI");

            Instant _lastDataSyncTime = dataSyncManager.getLastSyncTime();

            logger.log(Level.INFO, String.format("Last delta sync time up to %s", DataSyncManager.getLogFormat(_lastDataSyncTime)));
            logger.debug("Delta sync configured base OUs: {}", propertiesCmmpSync.getBases().size());

            for (String _ou : propertiesCmmpSync.getBases() ) {

                String _userOU = "OU=Users," + _ou;
                logger.debug("Scanning delta users under OU '{}' since {}", LogUtils.sanitize(_userOU), _lastDataSyncTime);

                // LDAP seach or by reading text file
                List<CMMPExchangeLdapUser> _exUsers
                        = cmmpLdapQueryService.getLastModifiedUserUnderOU(_userOU, _lastDataSyncTime);
                logger.debug("Delta user query under '{}' returned {} entries",
                        LogUtils.sanitize(_userOU), _exUsers != null ? _exUsers.size() : 0);
//
//                for ( CMMPExchangeLdapUser _exUser : _exUsers ) {
//                    cmmpdiLdapUserService.createOrUpdateCMMPDIUser(_exUser);
//                }
            }

            for (String _ou : propertiesCmmpSync.getBases() ) {
                logger.debug("Delta group sync skipped (disabled) for OU '{}'", LogUtils.sanitize(_ou));
//                List<CMMPExchangeLdapGroup> _exGroups = cmmpLdapQueryService.getLastModifiedGroupUnderOU(_ou, _lastDataSyncTime);
//
//                for ( CMMPExchangeLdapGroup _exGroup : _exGroups ) {
//                    cmmpdiLdapGroupService.createOrUpdateCMMPDIGroup(_exGroup);
//                }
            }

            dataSyncManager.saveLastSyncTime(_lastDataSyncTime);
            logger.debug("Persisted delta sync timestamp {} in {} ms",
                    _lastDataSyncTime, System.currentTimeMillis() - startMs);
        }
    }
}
