package com.ctg.innovic.cmmpdi.dirsync;

import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapGroup;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapCacheService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapGroupService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapQueryService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapUserService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapWGDService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ldap.core.DirContextOperations;
import org.springframework.ldap.core.LdapTemplate;

import javax.naming.directory.ModificationItem;
import javax.naming.ldap.LdapName;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class WgdSyncTests {

    @Mock
    private CMMPDILdapCacheService cacheService;
    @Mock
    private CMMPDILdapUserService userService;
    @Mock
    private CMMPDILdapGroupService groupService;
    @Mock
    private LdapTemplate ldapTemplate;
    @Mock
    private CMMPDILdapQueryService queryService;

    @Test
    void syncWgdUsersHandlesNonAlphaEmailsCreatesUpdatesAndDeletes() throws Exception {
        CMMPDILdapUser bdoNew = new CMMPDILdapUser();
        bdoNew.setEmail("123user@example.com");
        bdoNew.setExtensionAttribute7("1");
        bdoNew.setHiddenFromAddressLists(false);

        CMMPDILdapUser bdoExisting = new CMMPDILdapUser();
        bdoExisting.setEmail("alice@example.com");
        bdoExisting.setExtensionAttribute7("1");
        bdoExisting.setHiddenFromAddressLists(false);

        CMMPDILdapUser bdoHidden = new CMMPDILdapUser();
        bdoHidden.setEmail("hidden@example.com");
        bdoHidden.setExtensionAttribute7("1");
        bdoHidden.setHiddenFromAddressLists(true);

        CMMPDILdapUser wgdExisting = new CMMPDILdapUser();
        wgdExisting.setEmail("alice@example.com");
        wgdExisting.setDn(new LdapName("cn=wgd_alice,ou=User,ou=WGD,ou=CMMPDI-BDOs"));

        CMMPDILdapUser wgdStale = new CMMPDILdapUser();
        wgdStale.setEmail("hidden@example.com");
        wgdStale.setDn(new LdapName("cn=wgd_hidden,ou=User,ou=WGD,ou=CMMPDI-BDOs"));

        when(cacheService.getAllBDOUsersFromBDOFromCache()).thenReturn(List.of(bdoNew, bdoExisting, bdoHidden));
        when(cacheService.getWGDUsersFromWGDFromCache()).thenReturn(List.of(wgdExisting, wgdStale));
        when(userService.deleteCMMPDIUserByDN(wgdStale)).thenReturn(true);
        when(userService.createWGDCMMPDIUser(bdoNew)).thenReturn(true);
        when(userService.updateWGDCMMPDIUser(bdoExisting)).thenReturn(true);

        CMMPDILdapWGDService wgdService = new CMMPDILdapWGDService(false, cacheService, userService, groupService);
        wgdService.syncWGDUsers();

        verify(userService).deleteCMMPDIUserByDN(wgdStale);
        verify(userService).createWGDCMMPDIUser(bdoNew);
        verify(userService).updateWGDCMMPDIUser(bdoExisting);
    }

    @Test
    void syncWgdGroupsCreatesUpdatesAndDeletes() throws Exception {
        CMMPDILdapGroup bdoNew = new CMMPDILdapGroup();
        bdoNew.setEmail("newgroup@example.com");
        bdoNew.setExtensionAttribute7("1");
        bdoNew.setHideFromAddressLists("FALSE");

        CMMPDILdapGroup bdoExisting = new CMMPDILdapGroup();
        bdoExisting.setEmail("team@example.com");
        bdoExisting.setExtensionAttribute7("1");
        bdoExisting.setHideFromAddressLists("FALSE");

        CMMPDILdapGroup wgdExisting = new CMMPDILdapGroup();
        wgdExisting.setEmail("team@example.com");
        wgdExisting.setDn(new LdapName("cn=wgd_team,ou=Group,ou=WGD,ou=CMMPDI-BDOs"));

        CMMPDILdapGroup wgdStale = new CMMPDILdapGroup();
        wgdStale.setEmail("oldgroup@example.com");
        wgdStale.setDn(new LdapName("cn=wgd_oldgroup,ou=Group,ou=WGD,ou=CMMPDI-BDOs"));

        when(cacheService.getAllBDOGroupsFromBDOFromCache()).thenReturn(List.of(bdoNew, bdoExisting));
        when(cacheService.getWGDGroupsFromWGDFromCache()).thenReturn(List.of(wgdExisting, wgdStale));
        when(groupService.deleteWGDGroupByDN(wgdStale)).thenReturn(true);
        when(groupService.createWGDCMMPDIGroup(bdoNew)).thenReturn(true);
        when(groupService.updateWGDCMMPDIGroup(bdoExisting)).thenReturn(true);

        CMMPDILdapWGDService wgdService = new CMMPDILdapWGDService(false, cacheService, userService, groupService);
        wgdService.syncWGDGroups();

        verify(groupService).deleteWGDGroupByDN(wgdStale);
        verify(groupService).createWGDCMMPDIGroup(bdoNew);
        verify(groupService).updateWGDCMMPDIGroup(bdoExisting);
    }

    @Test
    void updateWgdCmmpdiUserDiffsAttributesAndPreservesWgdFields() throws Exception {
        CMMPDILdapUserService service = new CMMPDILdapUserService(false, ldapTemplate, cacheService, queryService);

        CMMPDILdapUser bdoUser = new CMMPDILdapUser();
        bdoUser.setEmail("alice@example.com");
        bdoUser.setDisplayName("Alice Updated");
        bdoUser.setExtensionAttribute7("1");
        bdoUser.setHideFromAddressLists("FALSE");

        LdapName wgdDn = new LdapName("OU=CMMPDI-BDOs,OU=WGD,OU=User,cn=wgd_alice");
        DirContextOperations existingCtx = mock(DirContextOperations.class);
        when(existingCtx.getStringAttribute("mail")).thenReturn("alice@example.com");
        when(existingCtx.getStringAttribute("displayName")).thenReturn("Alice Old");
        when(existingCtx.getStringAttribute("extensionAttribute1")).thenReturn("0");
        when(existingCtx.getStringAttribute("extensionAttribute3")).thenReturn("3");
        when(existingCtx.getStringAttribute("extensionAttribute7")).thenReturn("1");
        when(existingCtx.getStringAttribute("hideFromAddressLists")).thenReturn("FALSE");
        when(existingCtx.getStringAttributes("memberOf")).thenReturn(new String[]{
                "cn=wgd_group1,ou=Group,ou=WGD,ou=CMMPDI-BDOs"
        });
        when(ldapTemplate.lookupContext(wgdDn)).thenReturn(existingCtx);

        assertTrue(service.updateWGDCMMPDIUser(bdoUser));

        ArgumentCaptor<ModificationItem[]> modsCaptor = ArgumentCaptor.forClass(ModificationItem[].class);
        verify(ldapTemplate).modifyAttributes(eq(wgdDn), modsCaptor.capture());

        Set<String> modifiedIds = Arrays.stream(modsCaptor.getValue())
                .map(m -> m.getAttribute().getID())
                .collect(Collectors.toSet());

        assertTrue(modifiedIds.contains("displayName"));
        assertTrue(modifiedIds.contains("memberOf"));
        assertFalse(modifiedIds.contains("userAccountControl"));
        assertFalse(modifiedIds.contains("acctStatus"));
        assertFalse(modifiedIds.contains("ouPath"));
    }
}
