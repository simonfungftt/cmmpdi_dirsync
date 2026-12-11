package com.ctg.innovic.cmmpdi.dirsync.runner;

import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapCacheService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapGroupService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapUserService;
import com.ctg.innovic.cmmpdi.dirsync.utils.Constants;
import com.ctg.innovic.cmmpdi.dirsync.utils.LogUtils;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class ExportDIUserFile2CMMPRunner implements ApplicationRunner {

    private static Logger logger = LogManager.getLogger(ExportDIUserFile2CMMPRunner.class);

    private final CMMPDILdapUserService ningtonLdapUserService;
    private final CMMPDILdapGroupService ningtonLdapGroupService;
    private final CMMPDILdapCacheService cmmpdiLdapCacheService;

    public ExportDIUserFile2CMMPRunner(
            CMMPDILdapUserService ningtonLdapUserService,
            CMMPDILdapGroupService ningtonLdapGroupService,
            CMMPDILdapCacheService cmmpdiLdapCacheService) {

        this.ningtonLdapUserService = ningtonLdapUserService;
        this.ningtonLdapGroupService = ningtonLdapGroupService;
        this.cmmpdiLdapCacheService = cmmpdiLdapCacheService;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {

        if ( args.containsOption(Constants.SyncArg.EXPORT.getValue()) ) {

            long startMs = System.currentTimeMillis();
            logger.log(Level.INFO, "Start exporting CMMP-DI users (extensionAttribute3 >= 4)");

            cmmpdiLdapCacheService.initCMMPDIBDO();

            List<CMMPDILdapUser> _users = cmmpdiLdapCacheService.getAllBDOUsersFromBDOFromCache();
            logger.debug("Loaded {} BDO users from cache for export filtering", _users.size());

            int exportedCount = 0;
            for ( CMMPDILdapUser _user : _users ) {
                try {
                    if ( Integer.parseInt(_user.getExtensionAttribute3()) >= 4 ) {
                        exportedCount++;
                        logger.info("Export user: dn='{}', email='{}', extensionAttribute3='{}'",
                                LogUtils.sanitize(_user.getDn()),
                                LogUtils.sanitize(_user.getEmail()),
                                LogUtils.sanitize(_user.getExtensionAttribute3()));
                    }
                } catch (NumberFormatException e) {
                    logger.debug("Skipping user '{}' with non-numeric extensionAttribute3='{}'",
                            LogUtils.sanitize(_user.getEmail()),
                            LogUtils.sanitize(_user.getExtensionAttribute3()));
                }
            }

            logger.debug("Completed user export: matched={} of total={}, elapsedMs={}",
                    exportedCount, _users.size(), System.currentTimeMillis() - startMs);
        }
    }
}
