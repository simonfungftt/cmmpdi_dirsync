package com.ctg.innovic.cmmpdi.dirsync;

import com.ctg.innovic.cmmpdi.dirsync.config.PropertiesCmmpSync;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapGroup;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPExchangeLdapGroup;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPExchangeLdapUser;
import com.ctg.innovic.cmmpdi.dirsync.runner.DeltaSyncCMMP2CMMPDIRunner;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPCacheService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapCacheService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapGroupService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapUserService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPLdapQueryService;
import com.ctg.innovic.cmmpdi.dirsync.utils.DataSyncManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.DefaultApplicationArguments;

import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DeltaSyncTests {

    @Mock
    private DataSyncManager dataSyncManager;
    @Mock
    private CMMPLdapQueryService cmmpLdapQueryService;
    @Mock
    private CMMPDILdapUserService cmmpdiLdapUserService;
    @Mock
    private CMMPDILdapGroupService cmmpdiLdapGroupService;
    @Mock
    private CMMPDILdapCacheService cmmpdiLdapCacheService;
    @Mock
    private CMMPCacheService exchangeCacheService;

    @Test
    void deltaSyncsModifiedUsersAndGroupsUsingTwoPassAndPersistsWatermark() throws Exception {
        PropertiesCmmpSync props = new PropertiesCmmpSync();
        props.getBases().add("OU=UATBDOD,OU=CMMPBDOs");

        Instant lastSync = Instant.parse("2026-12-01T00:00:00Z");
        when(dataSyncManager.getLastSyncTime()).thenReturn(lastSync);

        CMMPExchangeLdapUser modifiedUser = new CMMPExchangeLdapUser();
        modifiedUser.setMail("alice@example.com");
        modifiedUser.setWhenChanged("20261201000500.0Z");

        CMMPExchangeLdapUser unchangedAtBoundary = new CMMPExchangeLdapUser();
        unchangedAtBoundary.setMail("boundary@example.com");
        unchangedAtBoundary.setWhenChanged("20261201000000.0Z");

        CMMPExchangeLdapGroup newGroup = new CMMPExchangeLdapGroup();
        newGroup.setMail("newteam@example.com");
        newGroup.setWhenChanged("20261201000500.0Z");

        CMMPExchangeLdapGroup existingGroup = new CMMPExchangeLdapGroup();
        existingGroup.setMail("team@example.com");
        existingGroup.setWhenChanged("20261201000500.0Z");

        when(cmmpLdapQueryService.getLastModifiedUserUnderOU("OU=Users,OU=UATBDOD,OU=CMMPBDOs", lastSync))
                .thenReturn(List.of(modifiedUser, unchangedAtBoundary));
        when(cmmpLdapQueryService.getLastModifiedGroupUnderOU("OU=Groups,OU=UATBDOD,OU=CMMPBDOs", lastSync))
                .thenReturn(List.of(newGroup, existingGroup));
        when(cmmpdiLdapCacheService.getCMMPDIGroupDnBySMTP("newteam@example.com")).thenReturn(null);
        when(cmmpdiLdapCacheService.getCMMPDIGroupDnBySMTP("team@example.com")).thenReturn(new CMMPDILdapGroup());
        when(cmmpdiLdapUserService.createOrUpdateCMMPDIUser(modifiedUser)).thenReturn(true);
        when(cmmpdiLdapGroupService.createOrUpdateCMMPDIGroup(newGroup)).thenReturn(true);
        when(cmmpdiLdapGroupService.createOrUpdateCMMPDIGroup(existingGroup)).thenReturn(true);

        DeltaSyncCMMP2CMMPDIRunner runner = new DeltaSyncCMMP2CMMPDIRunner(
                false,
                dataSyncManager,
                props,
                cmmpLdapQueryService,
                cmmpdiLdapUserService,
                cmmpdiLdapGroupService,
                cmmpdiLdapCacheService,
                exchangeCacheService
        );

        runner.run(new DefaultApplicationArguments("--delta"));

        verify(cmmpdiLdapCacheService, never()).initCMMPDIBDO();
        verify(exchangeCacheService, never()).initDN2SMTP();
        verify(cmmpdiLdapUserService).createOrUpdateCMMPDIUser(modifiedUser);
        verify(cmmpdiLdapUserService, never()).createOrUpdateCMMPDIUser(unchangedAtBoundary);
        // New group runs Pass 1 (create) + Pass 2 (nested membership sync); existing group runs Pass 2
        verify(cmmpdiLdapGroupService, times(2)).createOrUpdateCMMPDIGroup(newGroup);
        verify(cmmpdiLdapGroupService, times(1)).createOrUpdateCMMPDIGroup(existingGroup);
        verify(dataSyncManager).saveLastSyncTime(any(Instant.class));
    }

    @Test
    void deltaSkipsWatermarkSaveOnDryRunButPersistsOnLiveFailure() throws Exception {
        PropertiesCmmpSync props = new PropertiesCmmpSync();
        props.getBases().add("OU=UATBDOD,OU=CMMPBDOs");

        Instant lastSync = Instant.parse("2026-12-01T00:00:00Z");
        when(dataSyncManager.getLastSyncTime()).thenReturn(lastSync);
        when(cmmpLdapQueryService.getLastModifiedUserUnderOU("OU=Users,OU=UATBDOD,OU=CMMPBDOs", lastSync))
                .thenReturn(List.of());
        when(cmmpLdapQueryService.getLastModifiedGroupUnderOU("OU=Groups,OU=UATBDOD,OU=CMMPBDOs", lastSync))
                .thenReturn(List.of());

        DeltaSyncCMMP2CMMPDIRunner dryRunRunner = new DeltaSyncCMMP2CMMPDIRunner(
                true,
                dataSyncManager,
                props,
                cmmpLdapQueryService,
                cmmpdiLdapUserService,
                cmmpdiLdapGroupService,
                cmmpdiLdapCacheService,
                exchangeCacheService
        );
        dryRunRunner.run(new DefaultApplicationArguments("--delta"));
        verify(dataSyncManager, never()).saveLastSyncTime(any());

        CMMPExchangeLdapUser failingUser = new CMMPExchangeLdapUser();
        failingUser.setMail("bad@example.com");
        when(cmmpLdapQueryService.getLastModifiedUserUnderOU("OU=Users,OU=UATBDOD,OU=CMMPBDOs", lastSync))
                .thenReturn(List.of(failingUser));
        when(cmmpdiLdapUserService.createOrUpdateCMMPDIUser(failingUser))
                .thenThrow(new RuntimeException("Simulated LDAP error"));

        DeltaSyncCMMP2CMMPDIRunner liveRunner = new DeltaSyncCMMP2CMMPDIRunner(
                false,
                dataSyncManager,
                props,
                cmmpLdapQueryService,
                cmmpdiLdapUserService,
                cmmpdiLdapGroupService,
                cmmpdiLdapCacheService,
                exchangeCacheService
        );
        liveRunner.run(new DefaultApplicationArguments("--delta"));
        verify(dataSyncManager, times(1)).saveLastSyncTime(any(Instant.class));
    }

    @Test
    void dataSyncManagerPersistsAndReloadsTimestampFromLocalFile(@TempDir Path tempDir) {
        Path stateFile = tempDir.resolve("state/data_sync_state.txt");
        DataSyncManager manager = new DataSyncManager(stateFile.toString());

        Instant savedTime = Instant.parse("2026-12-18T16:00:00Z");
        manager.saveLastSyncTime(savedTime);

        // Reload applies 2-minute overlap window
        assertEquals(savedTime.minus(2, ChronoUnit.MINUTES), manager.getLastSyncTime());
    }

    @Test
    void exchangeCacheAdHocLookupMemoizesHitsAndNegativeCachesMisses() {
        CMMPCacheService cacheService = new CMMPCacheService(cmmpLdapQueryService);

        String aliceDn = "CN=alice,OU=Users,OU=UATBDOD,OU=CMMPBDOs,DC=uat,DC=cmmp,DC=hksarg";
        String missingDn = "CN=deleted,OU=Users,OU=UATBDOD,OU=CMMPBDOs,DC=uat,DC=cmmp,DC=hksarg";

        when(cmmpLdapQueryService.lookupMailByDn(aliceDn)).thenReturn("Alice@Example.com");
        when(cmmpLdapQueryService.lookupMailByDn(missingDn)).thenReturn(null);

        // First & second lookups for hit should query LDAP only once
        assertEquals("alice@example.com", cacheService.lookupSmtpByCMMPDN(aliceDn));
        assertEquals("alice@example.com", cacheService.lookupSmtpByCMMPDN(aliceDn.toLowerCase()));
        verify(cmmpLdapQueryService, times(1)).lookupMailByDn(aliceDn);

        // First & second lookups for miss should query LDAP only once (negative cached)
        org.junit.jupiter.api.Assertions.assertNull(cacheService.lookupSmtpByCMMPDN(missingDn));
        org.junit.jupiter.api.Assertions.assertNull(cacheService.lookupSmtpByCMMPDN(missingDn));
        verify(cmmpLdapQueryService, times(1)).lookupMailByDn(missingDn);
    }

    @Test
    void sourceLookupMailByDnStripsConfiguredBaseDnAndSkipsOtherDomains() throws Exception {
        org.springframework.ldap.core.LdapTemplate sourceLdapTemplate =
                mock(org.springframework.ldap.core.LdapTemplate.class);

        CMMPLdapQueryService queryService = new CMMPLdapQueryService(
                sourceLdapTemplate,
                500,
                0L,
                "dc=uat,dc=cmmp,dc=hksarg"
        );

        javax.naming.ldap.LdapName expectedRelative =
                new javax.naming.ldap.LdapName("CN=alice,OU=Users,OU=UATBDOD,OU=CMMPBDOs");

        when(sourceLdapTemplate.lookup(
                eq(expectedRelative),
                eq(new String[]{"mail"}),
                any(org.springframework.ldap.core.ContextMapper.class)))
                .thenReturn("alice@example.com");

        String resolved = queryService.lookupMailByDn(
                "CN=alice,OU=Users,OU=UATBDOD,OU=CMMPBDOs,DC=uat,DC=cmmp,DC=hksarg");
        assertEquals("alice@example.com", resolved);

        // Foreign domain DN should be skipped without hitting LDAP
        org.junit.jupiter.api.Assertions.assertNull(
                queryService.lookupMailByDn("CN=ext,OU=Users,DC=other,DC=com"));
        verify(sourceLdapTemplate, times(1)).lookup(
                any(javax.naming.Name.class),
                any(String[].class),
                any(org.springframework.ldap.core.ContextMapper.class));
    }

    @Test
    void targetCacheAdHocLookupMemoizesAndClearsNegativeCacheOnCreate() {
        com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapQueryService targetQueryService =
                mock(com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapQueryService.class);
        CMMPDILdapCacheService targetCache = new CMMPDILdapCacheService(targetQueryService);

        com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser alice =
                new com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser();
        alice.setEmail("alice@example.com");

        when(targetQueryService.findOneCMMPDIUserByEmail("alice@example.com")).thenReturn(alice);
        when(targetQueryService.findOneCMMPDIUserByEmail("newuser@example.com")).thenReturn(null);

        // Hit is memoized
        assertEquals(alice, targetCache.getCMMPDIUserDnBySMTP("Alice@Example.com"));
        assertEquals(alice, targetCache.getCMMPDIUserDnBySMTP("alice@example.com"));
        verify(targetQueryService, times(1)).findOneCMMPDIUserByEmail("alice@example.com");

        // Miss is negative-cached
        org.junit.jupiter.api.Assertions.assertNull(targetCache.getCMMPDIUserDnBySMTP("newuser@example.com"));
        org.junit.jupiter.api.Assertions.assertNull(targetCache.getCMMPDIUserDnBySMTP("newuser@example.com"));
        verify(targetQueryService, times(1)).findOneCMMPDIUserByEmail("newuser@example.com");

        // Once created and added to cache, negative cache is cleared and entry is returned
        com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser created =
                new com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser();
        created.setEmail("newuser@example.com");
        targetCache.addUserCache(created);
        assertEquals(created, targetCache.getCMMPDIUserDnBySMTP("newuser@example.com"));
    }
}
