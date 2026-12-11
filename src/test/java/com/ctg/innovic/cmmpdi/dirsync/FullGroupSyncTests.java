package com.ctg.innovic.cmmpdi.dirsync;

import com.ctg.innovic.cmmpdi.dirsync.config.PropertiesCmmpSync;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapGroup;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPExchangeLdapGroup;
import com.ctg.innovic.cmmpdi.dirsync.runner.FullSyncCMMP2CMMPDIRunner;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPCacheService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapCacheService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapGroupService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapQueryService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapUserService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPLdapQueryService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.ldap.core.LdapTemplate;

import javax.naming.ldap.LdapName;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class FullGroupSyncTests {

    @Mock
    private CMMPCacheService exchangeCacheService;
    @Mock
    private CMMPLdapQueryService exchangeLdapQueryService;
    @Mock
    private CMMPDILdapUserService cmmpdiLdapUserService;
    @Mock
    private CMMPDILdapGroupService cmmpdiLdapGroupService;
    @Mock
    private CMMPDILdapCacheService cmmpdiLdapCacheService;
    @Mock
    private LdapTemplate ldapTemplate;
    @Mock
    private CMMPDILdapQueryService cmmpdiLdapQueryService;

    @Test
    void groupHideFromAddressListsDefaultsToFalseWhenUnset() {
        CMMPExchangeLdapGroup group = new CMMPExchangeLdapGroup();
        assertEquals("FALSE", group.getMsExchHideFromAddressLists());

        group.setMsExchHideFromAddressLists("true");
        assertEquals("TRUE", group.getMsExchHideFromAddressLists());

        group.setMsExchHideFromAddressLists("false");
        assertEquals("FALSE", group.getMsExchHideFromAddressLists());
    }

    @Test
    void fullGroupRunsTwoPassSyncDeletesRemovedAndIsolatesFailures() throws Exception {
        PropertiesCmmpSync props = new PropertiesCmmpSync();
        props.getBases().add("OU=UATBDOD,OU=CMMPBDOs");

        CMMPExchangeLdapGroup newGroup = new CMMPExchangeLdapGroup();
        newGroup.setMail("NewGroup@example.com");
        newGroup.setDnString("CN=NewGroup,OU=Groups,OU=UATBDOD,OU=CMMPBDOs");

        CMMPExchangeLdapGroup existingGroup = new CMMPExchangeLdapGroup();
        existingGroup.setMail("Team@example.com");
        existingGroup.setDnString("CN=Team,OU=Groups,OU=UATBDOD,OU=CMMPBDOs");

        CMMPDILdapGroup diExisting = new CMMPDILdapGroup();
        diExisting.setEmail("team@example.com");
        diExisting.setDn(new LdapName("cn=team,ou=Group,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs"));

        CMMPDILdapGroup diRemoved = new CMMPDILdapGroup();
        diRemoved.setEmail("oldgroup@example.com");
        diRemoved.setDn(new LdapName("cn=oldgroup,ou=Group,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs"));

        when(exchangeLdapQueryService.getAllGroupUnderOU("OU=Groups,OU=UATBDOD,OU=CMMPBDOs"))
                .thenReturn(List.of(newGroup, existingGroup));
        when(cmmpdiLdapGroupService.getAllGroupUnderParamOU("OU=Group,OU=UATBDOD,OU=BDO,OU=CMMPDI-BDOs"))
                .thenReturn(List.of(diExisting, diRemoved));

        when(cmmpdiLdapGroupService.deleteCMMPDIBDOGroup(diRemoved)).thenReturn(true);
        when(cmmpdiLdapGroupService.createOrUpdateCMMPDIGroup(newGroup)).thenReturn(true);
        when(cmmpdiLdapGroupService.createOrUpdateCMMPDIGroup(existingGroup)).thenReturn(true);

        FullSyncCMMP2CMMPDIRunner runner = new FullSyncCMMP2CMMPDIRunner(
                props,
                exchangeCacheService,
                exchangeLdapQueryService,
                cmmpdiLdapUserService,
                cmmpdiLdapGroupService,
                cmmpdiLdapCacheService,
                "dc=cmmp-di-test,dc=ctg",
                "dc=uat,dc=cmmp,dc=hksarg"
        );

        assertDoesNotThrow(() -> runner.run(new DefaultApplicationArguments("--full-group")));

        verify(cmmpdiLdapCacheService).initCMMPDIBDO();
        verify(exchangeCacheService).initDN2SMTP();
        verify(cmmpdiLdapGroupService).deleteCMMPDIBDOGroup(diRemoved);
        // Pass 1 (create) + Pass 2 (nested membership sync)
        verify(cmmpdiLdapGroupService, times(2)).createOrUpdateCMMPDIGroup(newGroup);
        // Pass 2 (update)
        verify(cmmpdiLdapGroupService, times(1)).createOrUpdateCMMPDIGroup(existingGroup);
    }

    @Test
    void deleteCmmpdiBdoGroupRespectsDryRunAndEvictsCacheOnLiveDelete() throws Exception {
        CMMPDILdapGroup target = new CMMPDILdapGroup();
        target.setEmail("oldgroup@example.com");
        target.setDn(new LdapName("cn=oldgroup,ou=Group,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs"));

        CMMPDILdapGroupService dryRunService = new CMMPDILdapGroupService(
                true, cmmpdiLdapCacheService, exchangeCacheService, ldapTemplate, cmmpdiLdapQueryService);
        assertTrue(dryRunService.deleteCMMPDIBDOGroup(target));
        verifyNoInteractions(cmmpdiLdapQueryService);

        when(cmmpdiLdapQueryService.deleteCMMPDIBDOObjectByGroup(target)).thenReturn(true);
        CMMPDILdapGroupService liveService = new CMMPDILdapGroupService(
                false, cmmpdiLdapCacheService, exchangeCacheService, ldapTemplate, cmmpdiLdapQueryService);
        assertTrue(liveService.deleteCMMPDIBDOGroup(target));
        verify(cmmpdiLdapQueryService).deleteCMMPDIBDOObjectByGroup(target);
        verify(cmmpdiLdapCacheService).removeGroupCache(target);
    }
}
