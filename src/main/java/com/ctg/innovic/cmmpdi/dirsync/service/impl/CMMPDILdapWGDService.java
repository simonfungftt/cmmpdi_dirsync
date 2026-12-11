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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.naming.InvalidNameException;
import javax.naming.NamingException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

@Service
public class CMMPDILdapWGDService {

    private static final Logger logger = LogManager.getLogger(CMMPDILdapWGDService.class);

    private final boolean executionDryrun;
    private final CMMPDILdapCacheService cmmpdiLdapCacheService;
    private final CMMPDILdapUserService cmmpdiLdapUserService;
    private final CMMPDILdapGroupService cmmpdiLdapGroupService;

    public CMMPDILdapWGDService(
            @Value("${execution.dryrun:false}") boolean executionDryrun,
            CMMPDILdapCacheService cmmpdiLdapCacheService,
            CMMPDILdapUserService cmmpdiLdapUserService,
            CMMPDILdapGroupService cmmpdiLdapGroupService) {
        this.executionDryrun = executionDryrun;
        this.cmmpdiLdapCacheService = cmmpdiLdapCacheService;
        this.cmmpdiLdapUserService = cmmpdiLdapUserService;
        this.cmmpdiLdapGroupService = cmmpdiLdapGroupService;
    }




    /**
     * Returns all BDO users eligible for WGD ({@code extensionAttribute7 == "1"} and not hidden).
     */
    private List<CMMPDILdapUser> getEligibleWgdUsersInBdo() {
        List<CMMPDILdapUser> result = new ArrayList<>();
        for (CMMPDILdapUser user : this.cmmpdiLdapCacheService.getAllBDOUsersFromBDOFromCache()) {
            if ("1".equals(user.getExtensionAttribute7()) && !user.isHiddenFromAddressLists()) {
                result.add(user);
            }
        }
        return result;
    }

    /**
     * Returns all BDO groups eligible for WGD ({@code extensionAttribute7 == "1"} and not hidden).
     */
    private List<CMMPDILdapGroup> getEligibleWgdGroupsInBdo() {
        List<CMMPDILdapGroup> result = new ArrayList<>();
        for (CMMPDILdapGroup group : this.cmmpdiLdapCacheService.getAllBDOGroupsFromBDOFromCache()) {
            if ("1".equals(group.getExtensionAttribute7()) && !group.isHiddenFromAddressLists()) {
                result.add(group);
            }
        }
        return result;
    }

    /**
     * Synchronizes all eligible BDO users into WGD in a single pass:
     * deletes WGD users no longer eligible in BDO, creates missing WGD users,
     * and updates existing WGD users while preserving WGD-specific attributes.
     */
    public void syncWGDUsers() throws NamingException {
        logEntering();
        long startMs = System.currentTimeMillis();

        List<CMMPDILdapUser> bdoUsers = getEligibleWgdUsersInBdo();
        List<CMMPDILdapUser> wgdUsers = this.cmmpdiLdapCacheService.getWGDUsersFromWGDFromCache();

        List<CMMPDILdapUser> inWgdButNotInBdo = new ArrayList<>(CollectionUtils.subtract(wgdUsers, bdoUsers));
        List<CMMPDILdapUser> inBdoButNotInWgd = new ArrayList<>(CollectionUtils.subtract(bdoUsers, wgdUsers));
        List<CMMPDILdapUser> inBoth = new ArrayList<>(CollectionUtils.intersection(bdoUsers, wgdUsers));

        logger.debug("WGD user sync plan: eligibleBdo={}, existingWgd={}, toDelete={}, toAdd={}, toUpdate={}, dryRun={}",
                bdoUsers.size(), wgdUsers.size(), inWgdButNotInBdo.size(), inBdoButNotInWgd.size(), inBoth.size(), executionDryrun);

        int deleted = 0, created = 0, updated = 0, failed = 0;

        if (bdoUsers.isEmpty() && !wgdUsers.isEmpty()) {
            logger.error("Outage guard triggered: 0 eligible BDO users found while WGD has {} users; skipping WGD user deletion.",
                    wgdUsers.size());
        } else {
            for (CMMPDILdapUser wgdUser : inWgdButNotInBdo) {
                logger.info("{} could not be found in BDO OUs, removing WGD user by DN {}",
                        LogUtils.sanitize(wgdUser.getEmail()), LogUtils.sanitize(wgdUser.getDn()));
                try {
                    if (this.cmmpdiLdapUserService.deleteCMMPDIUserByDN(wgdUser)) {
                        deleted++;
                    } else {
                        failed++;
                    }
                } catch (Exception e) {
                    failed++;
                    logger.error("Failed to delete WGD user '{}' (DN='{}'): {}",
                            LogUtils.sanitize(wgdUser.getEmail()), LogUtils.sanitize(wgdUser.getDn()), e.getMessage(), e);
                }
            }
        }

        for (CMMPDILdapUser bdoUser : inBdoButNotInWgd) {
            logger.info("{} could not be found in WGD OUs, adding BDO user into WGD",
                    LogUtils.sanitize(bdoUser.getEmail()));
            try {
                if (this.cmmpdiLdapUserService.createWGDCMMPDIUser(bdoUser)) {
                    created++;
                } else {
                    failed++;
                }
            } catch (Exception e) {
                failed++;
                logger.error("Failed to create WGD user '{}': {}",
                        LogUtils.sanitize(bdoUser.getEmail()), e.getMessage(), e);
            }
        }

        for (CMMPDILdapUser bdoUser : inBoth) {
            logger.info("{} found in both BDO and WGD OU, updating from BDO",
                    LogUtils.sanitize(bdoUser.getEmail()));
            try {
                if (this.cmmpdiLdapUserService.updateWGDCMMPDIUser(bdoUser)) {
                    updated++;
                } else {
                    failed++;
                }
            } catch (Exception e) {
                failed++;
                logger.error("Failed to update WGD user '{}': {}",
                        LogUtils.sanitize(bdoUser.getEmail()), e.getMessage(), e);
            }
        }

        logger.info("Completed WGD user sync: eligibleBdo={}, deleted={}, created={}, updated={}, failed={}, elapsedMs={}",
                bdoUsers.size(), deleted, created, updated, failed, System.currentTimeMillis() - startMs);
    }

    /**
     * Synchronizes all eligible BDO groups into WGD in a single pass:
     * deletes WGD groups no longer eligible in BDO, creates missing WGD groups,
     * and updates existing WGD groups (keeping BDO member DNs).
     */
    public void syncWGDGroups() throws NamingException {
        logEntering();
        long startMs = System.currentTimeMillis();

        List<CMMPDILdapGroup> bdoGroups = getEligibleWgdGroupsInBdo();
        List<CMMPDILdapGroup> wgdGroups = this.cmmpdiLdapCacheService.getWGDGroupsFromWGDFromCache();

        List<CMMPDILdapGroup> inWgdButNotInBdo = new ArrayList<>(CollectionUtils.subtract(wgdGroups, bdoGroups));
        List<CMMPDILdapGroup> inBdoButNotInWgd = new ArrayList<>(CollectionUtils.subtract(bdoGroups, wgdGroups));
        List<CMMPDILdapGroup> inBoth = new ArrayList<>(CollectionUtils.intersection(bdoGroups, wgdGroups));

        logger.debug("WGD group sync plan: eligibleBdo={}, existingWgd={}, toDelete={}, toAdd={}, toUpdate={}, dryRun={}",
                bdoGroups.size(), wgdGroups.size(), inWgdButNotInBdo.size(), inBdoButNotInWgd.size(), inBoth.size(), executionDryrun);

        int deleted = 0, created = 0, updated = 0, failed = 0;

        if (bdoGroups.isEmpty() && !wgdGroups.isEmpty()) {
            logger.error("Outage guard triggered: 0 eligible BDO groups found while WGD has {} groups; skipping WGD group deletion.",
                    wgdGroups.size());
        } else {
            for (CMMPDILdapGroup wgdGroup : inWgdButNotInBdo) {
                logger.info("{} could not be found in BDO OUs, removing WGD group by DN {}",
                        LogUtils.sanitize(wgdGroup.getEmail()), LogUtils.sanitize(wgdGroup.getDn()));
                try {
                    if (this.cmmpdiLdapGroupService.deleteWGDGroupByDN(wgdGroup)) {
                        deleted++;
                    } else {
                        failed++;
                    }
                } catch (Exception e) {
                    failed++;
                    logger.error("Failed to delete WGD group '{}' (DN='{}'): {}",
                            LogUtils.sanitize(wgdGroup.getEmail()), LogUtils.sanitize(wgdGroup.getDn()), e.getMessage(), e);
                }
            }
        }

        for (CMMPDILdapGroup bdoGroup : inBdoButNotInWgd) {
            logger.info("{} could not be found in WGD OUs, adding BDO group into WGD",
                    LogUtils.sanitize(bdoGroup.getEmail()));
            try {
                if (this.cmmpdiLdapGroupService.createWGDCMMPDIGroup(bdoGroup)) {
                    created++;
                } else {
                    failed++;
                }
            } catch (Exception e) {
                failed++;
                logger.error("Failed to create WGD group '{}': {}",
                        LogUtils.sanitize(bdoGroup.getEmail()), e.getMessage(), e);
            }
        }

        for (CMMPDILdapGroup bdoGroup : inBoth) {
            logger.info("{} found in both BDO and WGD OU, updating from BDO",
                    LogUtils.sanitize(bdoGroup.getEmail()));
            try {
                if (this.cmmpdiLdapGroupService.updateWGDCMMPDIGroup(bdoGroup)) {
                    updated++;
                } else {
                    failed++;
                }
            } catch (Exception e) {
                failed++;
                logger.error("Failed to update WGD group '{}': {}",
                        LogUtils.sanitize(bdoGroup.getEmail()), e.getMessage(), e);
            }
        }

        logger.info("Completed WGD group sync: eligibleBdo={}, deleted={}, created={}, updated={}, failed={}, elapsedMs={}",
                bdoGroups.size(), deleted, created, updated, failed, System.currentTimeMillis() - startMs);
    }

    private void logEntering() {
        logger.log(Level.TRACE, Constants.Logging.ENTERING + LogUtils.getCurrentClassName() + "." + LogUtils.getCurrentMethodName());
    }
}
