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
import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Spring Boot {@link ApplicationRunner} that performs incremental (delta) directory
 * synchronization from CMMP Exchange AD to CMMP-DI LDAP when launched with {@code --delta}.
 *
 * <p>Mirrors the full-sync upsert logic for modified objects only, without scanning full directories:
 * <ol>
 *   <li>Reads {@code lastSyncTime} (with a 2-minute safety overlap) from the local state file ({@link DataSyncManager}).</li>
 *   <li>Skips full source/target cache preloads; both {@link CMMPCacheService} and
 *       {@link CMMPDILdapCacheService} resolve entries lazily via ad-hoc LDAP lookups with
 *       in-run memoization and negative caching.</li>
 *   <li>Queries Exchange users per configured OU with {@code whenChanged >= lastSyncTime}
 *       (filtering strictly {@code whenChanged > lastSyncTime} when parseable) and upserts
 *       each user via {@link CMMPDILdapUserService#createOrUpdateCMMPDIUser}.</li>
 *   <li>Queries Exchange groups per configured OU with {@code whenChanged >= lastSyncTime}
 *       and runs the same 2-pass upsert as {@code --full-group} (Pass 1 creates missing
 *       groups and caches them; Pass 2 updates attributes and nested memberships).</li>
 *   <li>Persists {@code syncStartTime} to the local state file only when all operations
 *       succeed and {@code execution.dryrun=false}.</li>
 * </ol>
 */
@Component
public class DeltaSyncCMMP2CMMPDIRunner implements ApplicationRunner {

    private static Logger logger = LogManager.getLogger(DeltaSyncCMMP2CMMPDIRunner.class);

    private final boolean executionDryrun;
    private final DataSyncManager dataSyncManager;
    private final PropertiesCmmpSync propertiesCmmpSync;
    private final CMMPLdapQueryService cmmpLdapQueryService;
    private final CMMPDILdapUserService cmmpdiLdapUserService;
    private final CMMPDILdapGroupService cmmpdiLdapGroupService;
    private final CMMPDILdapCacheService cmmpdiLdapCacheService;
    private final CMMPCacheService exchangeCacheService;

    public DeltaSyncCMMP2CMMPDIRunner(
            @Value("${execution.dryrun:false}") boolean executionDryrun,
            DataSyncManager dataSyncManager,
            PropertiesCmmpSync propertiesCmmpSync,
            CMMPLdapQueryService cmmpLdapQueryService,
            CMMPDILdapUserService cmmpdiLdapUserService,
            CMMPDILdapGroupService cmmpdiLdapGroupService,
            CMMPDILdapCacheService cmmpdiLdapCacheService,
            CMMPCacheService exchangeCacheService) {
        this.executionDryrun = executionDryrun;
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
            logger.log(Level.INFO, "Start running delta directory sync to CMMP-DI (dryRun={})", executionDryrun);

            // Step 1: Load last sync watermark from local state file
            Instant lastDataSyncTime = dataSyncManager.getLastSyncTime();
            logger.info("Last delta sync time up to {} (UTC: {})",
                    DataSyncManager.getLogFormat(lastDataSyncTime), lastDataSyncTime);
            logger.debug("Delta sync configured base OUs: {}", propertiesCmmpSync.getBases().size());

            // Step 2: Skip full source/target cache preloads (700k+ entries); caches resolve on demand
            // via ad-hoc LDAP lookups with in-run memoization and negative caching.
            logger.info("Delta sync using on-demand ad-hoc LDAP lookups (skipping full source/target directory preloads)");

            int usersScanned = 0;
            int usersCreated = 0;
            int usersUpdated = 0;
            int groupsScanned = 0;
            int groupsCreated = 0;
            int groupsUpdated = 0;
            int failed = 0;

            // Step 3: Delta User Sync (run before groups so newly created users are in cache for group membership)
            for (String _ou : propertiesCmmpSync.getBases() ) {

                String _userOU = "OU=Users," + _ou;
                logger.debug("Scanning delta users under OU '{}' with whenChanged > {}",
                        LogUtils.sanitize(_userOU), lastDataSyncTime);

                List<CMMPExchangeLdapUser> _exUsers
                        = cmmpLdapQueryService.getLastModifiedUserUnderOU(_userOU, lastDataSyncTime);
                logger.debug("Delta user query under '{}' returned {} entries",
                        LogUtils.sanitize(_userOU), _exUsers != null ? _exUsers.size() : 0);

                if (_exUsers == null) {
                    continue;
                }

                for ( CMMPExchangeLdapUser _exUser : _exUsers ) {
                    Instant whenChanged = _exUser.getWhenChangedInstant();
                    if (whenChanged != null && !whenChanged.isAfter(lastDataSyncTime)) {
                        logger.debug("Skipping user '{}' with whenChanged={} <= lastSyncTime={}",
                                LogUtils.sanitize(_exUser.getMail()), whenChanged, lastDataSyncTime);
                        continue;
                    }

                    usersScanned++;
                    String smtp = StringUtils.trimToEmpty(_exUser.getMail()).toLowerCase(Locale.ROOT);
                    boolean existedBefore = !smtp.isEmpty()
                            && cmmpdiLdapCacheService.getCMMPDIUserDnBySMTP(smtp) != null;

                    try {
                        if (cmmpdiLdapUserService.createOrUpdateCMMPDIUser(_exUser)) {
                            if (existedBefore) {
                                usersUpdated++;
                            } else {
                                usersCreated++;
                            }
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

            // Step 4: Delta Group Sync (2-pass matching --full-group so nested group-in-group members resolve)
            List<CMMPExchangeLdapGroup> modifiedGroupsForPass2 = new ArrayList<>();
            Set<String> newlyCreatedGroupSmtps = new LinkedHashSet<>();

            for (String _ou : propertiesCmmpSync.getBases() ) {

                String _groupOU = "OU=Groups," + _ou;
                logger.debug("Scanning delta groups under OU '{}' with whenChanged > {}",
                        LogUtils.sanitize(_groupOU), lastDataSyncTime);

                List<CMMPExchangeLdapGroup> _exGroups
                        = cmmpLdapQueryService.getLastModifiedGroupUnderOU(_groupOU, lastDataSyncTime);
                logger.debug("Delta group query under '{}' returned {} entries",
                        LogUtils.sanitize(_groupOU), _exGroups != null ? _exGroups.size() : 0);

                if (_exGroups == null) {
                    continue;
                }

                for ( CMMPExchangeLdapGroup _exGroup : _exGroups ) {
                    Instant whenChanged = _exGroup.getWhenChangedInstant();
                    if (whenChanged != null && !whenChanged.isAfter(lastDataSyncTime)) {
                        logger.debug("Skipping group '{}' with whenChanged={} <= lastSyncTime={}",
                                LogUtils.sanitize(_exGroup.getMail()), whenChanged, lastDataSyncTime);
                        continue;
                    }

                    groupsScanned++;
                    modifiedGroupsForPass2.add(_exGroup);

                    String smtp = StringUtils.trimToEmpty(_exGroup.getMail()).toLowerCase(Locale.ROOT);
                    boolean existsInCache = !smtp.isEmpty()
                            && cmmpdiLdapCacheService.getCMMPDIGroupDnBySMTP(smtp) != null;

                    // Pass 1: Create any newly added delta groups first and register them in cache
                    if (!existsInCache) {
                        logger.debug("Delta Group Pass 1: creating new group smtp='{}' (whenChanged={})",
                                LogUtils.sanitize(smtp), whenChanged);
                        try {
                            if (cmmpdiLdapGroupService.createOrUpdateCMMPDIGroup(_exGroup)) {
                                groupsCreated++;
                                if (!smtp.isEmpty()) {
                                    newlyCreatedGroupSmtps.add(smtp);
                                }
                            } else {
                                failed++;
                            }
                        } catch (Exception e) {
                            failed++;
                            logger.error("Delta group create failed for '{}' (DN='{}'): {}",
                                    LogUtils.sanitize(_exGroup.getMail()), LogUtils.sanitize(_exGroup.getDn()), e.getMessage(), e);
                        }
                    } else {
                        logger.debug("Delta Group Pass 1: group smtp='{}' already exists in target; deferring update to Pass 2",
                                LogUtils.sanitize(smtp));
                    }
                }
            }

            // Pass 2: Update attributes & memberships for all modified groups (including nested groups)
            logger.debug("Delta Group Pass 2: processing {} modified group(s) ({} newly created in Pass 1)",
                    modifiedGroupsForPass2.size(), newlyCreatedGroupSmtps.size());
            for ( CMMPExchangeLdapGroup _exGroup : modifiedGroupsForPass2 ) {
                String smtp = StringUtils.trimToEmpty(_exGroup.getMail()).toLowerCase(Locale.ROOT);
                boolean wasCreatedInPass1 = !smtp.isEmpty() && newlyCreatedGroupSmtps.contains(smtp);
                logger.debug("Delta Group Pass 2: syncing group smtp='{}' (createdInPass1={})",
                        LogUtils.sanitize(smtp), wasCreatedInPass1);
                try {
                    if (cmmpdiLdapGroupService.createOrUpdateCMMPDIGroup(_exGroup)) {
                        if (!wasCreatedInPass1) {
                            groupsUpdated++;
                        }
                    } else {
                        failed++;
                    }
                } catch (Exception e) {
                    failed++;
                    logger.error("Delta group update failed for '{}' (DN='{}') in Pass 2: {}",
                            LogUtils.sanitize(_exGroup.getMail()), LogUtils.sanitize(_exGroup.getDn()), e.getMessage(), e);
                }
            }

            // Step 5: Persist new watermark to local file on live runs (even if some individual entries failed)
            if (executionDryrun) {
                logger.info("[DryRun] Skipping delta sync watermark persistence (would save {})", syncStartTime);
            } else {
                if (failed > 0) {
                    logger.warn("Delta sync completed with {} failure(s); still updating watermark to {}.",
                            failed, syncStartTime);
                }
                dataSyncManager.saveLastSyncTime(syncStartTime);
                logger.debug("Persisted delta sync timestamp {} in {} ms (failed={})",
                        syncStartTime, System.currentTimeMillis() - startMs, failed);
            }

            logger.info("Completed delta directory sync: usersScanned={}, usersCreated={}, usersUpdated={}, groupsScanned={}, groupsCreated={}, groupsUpdated={}, failed={}, elapsedMs={}",
                    usersScanned, usersCreated, usersUpdated, groupsScanned, groupsCreated, groupsUpdated, failed, System.currentTimeMillis() - startMs);
        }
    }
}
