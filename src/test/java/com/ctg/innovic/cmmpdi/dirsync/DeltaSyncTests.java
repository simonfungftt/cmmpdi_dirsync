package com.ctg.innovic.cmmpdi.dirsync;

import com.ctg.innovic.cmmpdi.dirsync.config.PropertiesCmmpSync;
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
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.DefaultApplicationArguments;

import java.time.Instant;
import java.util.List;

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
    void deltaSyncsModifiedUsersAndGroupsAndPersistsWatermarkOnSuccess() throws Exception {
        PropertiesCmmpSync props = new PropertiesCmmpSync();
        props.getBases().add("OU=UATBDOD,OU=CMMPBDOs");

        Instant lastSync = Instant.parse("2026-12-01T00:00:00Z");
        when(dataSyncManager.getLastSyncTime()).thenReturn(lastSync);

        CMMPExchangeLdapUser deltaUser = new CMMPExchangeLdapUser();
        deltaUser.setMail("alice@example.com");

        CMMPExchangeLdapGroup deltaGroup = new CMMPExchangeLdapGroup();
        deltaGroup.setMail("team@example.com");

        when(cmmpLdapQueryService.getLastModifiedUserUnderOU("OU=Users,OU=UATBDOD,OU=CMMPBDOs", lastSync))
                .thenReturn(List.of(deltaUser));
        when(cmmpLdapQueryService.getLastModifiedGroupUnderOU("OU=Groups,OU=UATBDOD,OU=CMMPBDOs", lastSync))
                .thenReturn(List.of(deltaGroup));
        when(cmmpdiLdapUserService.createOrUpdateCMMPDIUser(deltaUser)).thenReturn(true);
        when(cmmpdiLdapGroupService.createOrUpdateCMMPDIGroup(deltaGroup)).thenReturn(true);

        DeltaSyncCMMP2CMMPDIRunner runner = new DeltaSyncCMMP2CMMPDIRunner(
                dataSyncManager,
                props,
                cmmpLdapQueryService,
                cmmpdiLdapUserService,
                cmmpdiLdapGroupService,
                cmmpdiLdapCacheService,
                exchangeCacheService
        );

        runner.run(new DefaultApplicationArguments("--delta"));

        verify(cmmpdiLdapCacheService).initCMMPDIBDO();
        verify(exchangeCacheService).initDN2SMTP();
        verify(cmmpdiLdapUserService).createOrUpdateCMMPDIUser(deltaUser);
        verify(cmmpdiLdapGroupService).createOrUpdateCMMPDIGroup(deltaGroup);
        verify(dataSyncManager).saveLastSyncTime(any(Instant.class));
    }

    @Test
    void deltaSkipsWatermarkSaveWhenAnyEntryFails() throws Exception {
        PropertiesCmmpSync props = new PropertiesCmmpSync();
        props.getBases().add("OU=UATBDOD,OU=CMMPBDOs");

        Instant lastSync = Instant.parse("2026-12-01T00:00:00Z");
        when(dataSyncManager.getLastSyncTime()).thenReturn(lastSync);

        CMMPExchangeLdapUser failingUser = new CMMPExchangeLdapUser();
        failingUser.setMail("bad@example.com");

        when(cmmpLdapQueryService.getLastModifiedUserUnderOU("OU=Users,OU=UATBDOD,OU=CMMPBDOs", lastSync))
                .thenReturn(List.of(failingUser));
        when(cmmpLdapQueryService.getLastModifiedGroupUnderOU("OU=Groups,OU=UATBDOD,OU=CMMPBDOs", lastSync))
                .thenReturn(List.of());
        when(cmmpdiLdapUserService.createOrUpdateCMMPDIUser(failingUser))
                .thenThrow(new RuntimeException("Simulated LDAP error"));

        DeltaSyncCMMP2CMMPDIRunner runner = new DeltaSyncCMMP2CMMPDIRunner(
                dataSyncManager,
                props,
                cmmpLdapQueryService,
                cmmpdiLdapUserService,
                cmmpdiLdapGroupService,
                cmmpdiLdapCacheService,
                exchangeCacheService
        );

        runner.run(new DefaultApplicationArguments("--delta"));

        verify(dataSyncManager, never()).saveLastSyncTime(any());
    }
}
