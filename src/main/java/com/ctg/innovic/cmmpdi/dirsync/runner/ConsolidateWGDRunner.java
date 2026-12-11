package com.ctg.innovic.cmmpdi.dirsync.runner;

import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapCacheService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapWGDService;
import com.ctg.innovic.cmmpdi.dirsync.utils.Constants;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import javax.naming.InvalidNameException;
import javax.naming.NamingException;

@Component
public class ConsolidateWGDRunner implements ApplicationRunner {

    private static Logger logger = LogManager.getLogger(ConsolidateWGDRunner.class);

    private final CMMPDILdapWGDService cmmpdiLdapWGDService;
    private final CMMPDILdapCacheService cmmpdiLdapCacheService;

    public ConsolidateWGDRunner(
            CMMPDILdapWGDService cmmpdiLdapWGDService,
            CMMPDILdapCacheService cmmpdiLdapCacheService) {
        this.cmmpdiLdapWGDService = cmmpdiLdapWGDService;
        this.cmmpdiLdapCacheService = cmmpdiLdapCacheService;
    }

    @Override
    public void run(ApplicationArguments args) {

        if ( args.containsOption(Constants.SyncArg.WGD.getValue()) ) {

            /**
             * This process is to move CMMP-DI user/groups under BDO OUs, with
             * extension attributes7 = true into WGD. A summary of steps in this process is:
             *
             * (a). Read CMMP-DI directory information into memory
             * (b). From memory, move target entries into WGD OU. Details as following
             * (b.i). If the user object (check by same SMTP address) does not exist, create it
             * (b.ii). If the user object (check by same SMTP address) exists, update display name, post, alias fields
             * (b.iii). If a user object in WGD by not in BDO OU, remove it
             */

            String _logMessage = "Start WGD consolidation process in CMMP-DI...";
            logger.log(Level.INFO, _logMessage);
            long startMs = System.currentTimeMillis();

            // (a). Read CMMP-DI directory information into memory
            logger.debug("Initialising CMMP-DI BDO and WGD caches for WGD consolidation...");
            cmmpdiLdapCacheService.initCMMPDIBDO();
            cmmpdiLdapCacheService.initCMMPDIWGD();
            logger.debug("Caches initialised: bdoUsers={}, bdoGroups={}, wgdUsers={}, wgdGroups={}",
                    cmmpdiLdapCacheService.getAllBDOUsersFromBDOFromCache().size(),
                    cmmpdiLdapCacheService.getAllBDOGroupsFromBDOFromCache().size(),
                    cmmpdiLdapCacheService.getWGDUsersFromWGDFromCache().size(),
                    cmmpdiLdapCacheService.getWGDGroupsFromWGDFromCache().size());

            try {
                logger.debug("Starting WGD user synchronization...");
                cmmpdiLdapWGDService.syncWGDUsers();
                logger.debug("Completed WGD user synchronization.");
            }
            catch (InvalidNameException e) {
                _logMessage = String.format("Exception in WGD (user) address book refreshing, due to %s", e.getMessage());
                logger.log(Level.ERROR, _logMessage);
            } catch (NamingException e) {
                _logMessage = String.format("Exception in WGD (user) address book refreshing, due to %s", e.getMessage());
                logger.log(Level.ERROR, _logMessage);
            }

            try {
                logger.debug("Starting WGD group synchronization...");
                cmmpdiLdapWGDService.syncWGDGroups();
                logger.debug("Completed WGD group synchronization.");
            }
            catch (Exception e) {
                _logMessage = String.format("Exception in WGD (group) address book refreshing, due to %s", e.getMessage());
                logger.log(Level.ERROR, _logMessage);
            }

            logger.debug("Finished WGD consolidation process in {} ms", System.currentTimeMillis() - startMs);
        }
    }

}
