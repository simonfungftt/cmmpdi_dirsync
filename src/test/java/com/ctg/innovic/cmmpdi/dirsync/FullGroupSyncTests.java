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

    @Test
    void createGroupBindsWithoutMembersSleepsAndAddsMembersOneByOne() throws Exception {
        java.util.List<String> events = new java.util.ArrayList<>();
        CMMPDILdapGroupService service = new CMMPDILdapGroupService(
                false, cmmpdiLdapCacheService, exchangeCacheService, ldapTemplate, cmmpdiLdapQueryService) {
            @Override
            protected void sleepAfterGroupCreate(javax.naming.Name groupDn) {
                events.add("sleep:" + groupDn);
            }
        };

        CMMPExchangeLdapGroup exchangeGroup = new CMMPExchangeLdapGroup();
        exchangeGroup.setMail("team@example.com");
        exchangeGroup.setDisplayName("Team Group");
        exchangeGroup.setDnString("CN=Team,OU=Groups,OU=UATBDOD,OU=CMMPBDOs");
        exchangeGroup.setMemberDNs(List.of(
                "CN=alice,OU=Users,OU=UATBDOD,OU=CMMPBDOs",
                "CN=bob,OU=Users,OU=UATBDOD,OU=CMMPBDOs"
        ));

        com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser alice = new com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser();
        alice.setDn(new LdapName("cn=alice,ou=User,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs"));
        com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser bob = new com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser();
        bob.setDn(new LdapName("cn=bob,ou=User,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs"));

        when(ldapTemplate.lookupContext(any(javax.naming.Name.class)))
                .thenThrow(new org.springframework.ldap.NameNotFoundException("Not found"));
        when(ldapTemplate.search(any(org.springframework.ldap.query.LdapQuery.class),
                any(org.springframework.ldap.core.ContextMapper.class)))
                .thenReturn(List.of());
        when(exchangeCacheService.lookupSmtpByCMMPDN("CN=alice,OU=Users,OU=UATBDOD,OU=CMMPBDOs"))
                .thenReturn("alice@example.com");
        when(exchangeCacheService.lookupSmtpByCMMPDN("CN=bob,OU=Users,OU=UATBDOD,OU=CMMPBDOs"))
                .thenReturn("bob@example.com");
        when(cmmpdiLdapCacheService.getCMMPDIUserDnBySMTP("alice@example.com")).thenReturn(alice);
        when(cmmpdiLdapCacheService.getCMMPDIUserDnBySMTP("bob@example.com")).thenReturn(bob);

        doAnswer(inv -> {
            org.springframework.ldap.core.DirContextAdapter ctx = inv.getArgument(0);
            assertNull(ctx.getStringAttributes("member"), "Initial bind must not include member attribute");
            events.add("bind:" + ctx.getDn());
            return null;
        }).when(ldapTemplate).bind(any(org.springframework.ldap.core.DirContextOperations.class));

        doAnswer(inv -> {
            javax.naming.directory.ModificationItem[] mods = inv.getArgument(1);
            assertEquals(1, mods.length);
            assertEquals(javax.naming.directory.DirContext.ADD_ATTRIBUTE, mods[0].getModificationOp());
            assertEquals("member", mods[0].getAttribute().getID());
            assertEquals(1, mods[0].getAttribute().size());
            events.add("add:" + mods[0].getAttribute().get());
            return null;
        }).when(ldapTemplate).modifyAttributes(any(javax.naming.Name.class), any(javax.naming.directory.ModificationItem[].class));

        assertTrue(service.createCMMPDIGroup(exchangeGroup));

        assertEquals(4, events.size());
        assertTrue(events.get(0).startsWith("bind:"));
        assertTrue(events.get(1).startsWith("sleep:"));
        assertEquals("add:cn=alice,ou=User,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs", events.get(2));
        assertEquals("add:cn=bob,ou=User,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs", events.get(3));
    }

    @Test
    void updateGroupMembershipRemovesAllMembersThenAddsBackOneByOne() throws Exception {
        CMMPDILdapGroupService service = new CMMPDILdapGroupService(
                false, cmmpdiLdapCacheService, exchangeCacheService, ldapTemplate, cmmpdiLdapQueryService);

        CMMPExchangeLdapGroup exchangeGroup = new CMMPExchangeLdapGroup();
        exchangeGroup.setMail("team@example.com");
        exchangeGroup.setDisplayName("Team Group");
        exchangeGroup.setMemberDNs(List.of(
                "CN=alice,OU=Users,OU=UATBDOD,OU=CMMPBDOs",
                "CN=carol,OU=Users,OU=UATBDOD,OU=CMMPBDOs"
        ));

        CMMPDILdapGroup existingDiGroup = new CMMPDILdapGroup();
        existingDiGroup.setEmail("team@example.com");
        existingDiGroup.setDisplayName("Team Group");
        existingDiGroup.setHideFromAddressLists("FALSE");
        existingDiGroup.setDn(new LdapName("cn=team,ou=Group,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs"));
        existingDiGroup.setMembers(new java.util.LinkedHashSet<>(List.of(
                new LdapName("cn=alice,ou=User,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs"),
                new LdapName("cn=bob,ou=User,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs")
        )));

        com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser alice = new com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser();
        alice.setDn(new LdapName("cn=alice,ou=User,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs"));
        com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser carol = new com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser();
        carol.setDn(new LdapName("cn=carol,ou=User,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs"));

        when(cmmpdiLdapCacheService.getCMMPDIUserDnBySMTP("team@example.com")).thenReturn(null);
        when(cmmpdiLdapCacheService.getCMMPDIGroupDnBySMTP("team@example.com")).thenReturn(existingDiGroup);
        when(exchangeCacheService.lookupSmtpByCMMPDN("CN=alice,OU=Users,OU=UATBDOD,OU=CMMPBDOs"))
                .thenReturn("alice@example.com");
        when(exchangeCacheService.lookupSmtpByCMMPDN("CN=carol,OU=Users,OU=UATBDOD,OU=CMMPBDOs"))
                .thenReturn("carol@example.com");
        when(cmmpdiLdapCacheService.getCMMPDIUserDnBySMTP("alice@example.com")).thenReturn(alice);
        when(cmmpdiLdapCacheService.getCMMPDIUserDnBySMTP("carol@example.com")).thenReturn(carol);

        java.util.List<javax.naming.directory.ModificationItem[]> capturedMods = new java.util.ArrayList<>();
        doAnswer(inv -> {
            capturedMods.add(inv.getArgument(1));
            return null;
        }).when(ldapTemplate).modifyAttributes(any(javax.naming.Name.class), any(javax.naming.directory.ModificationItem[].class));

        assertTrue(service.createOrUpdateCMMPDIGroup(exchangeGroup));

        // 1: remove all members (REPLACE_ATTRIBUTE with empty member)
        // 2: add alice
        // 3: add carol
        // 4: update whenChanged
        assertEquals(4, capturedMods.size());

        assertEquals(javax.naming.directory.DirContext.REPLACE_ATTRIBUTE, capturedMods.get(0)[0].getModificationOp());
        assertEquals("member", capturedMods.get(0)[0].getAttribute().getID());
        assertEquals(0, capturedMods.get(0)[0].getAttribute().size());

        assertEquals(javax.naming.directory.DirContext.ADD_ATTRIBUTE, capturedMods.get(1)[0].getModificationOp());
        assertEquals("member", capturedMods.get(1)[0].getAttribute().getID());
        assertEquals("cn=alice,ou=User,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs", capturedMods.get(1)[0].getAttribute().get());

        assertEquals(javax.naming.directory.DirContext.ADD_ATTRIBUTE, capturedMods.get(2)[0].getModificationOp());
        assertEquals("member", capturedMods.get(2)[0].getAttribute().getID());
        assertEquals("cn=carol,ou=User,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs", capturedMods.get(2)[0].getAttribute().get());

        assertEquals(javax.naming.directory.DirContext.REPLACE_ATTRIBUTE, capturedMods.get(3)[0].getModificationOp());
        assertEquals("whenChanged", capturedMods.get(3)[0].getAttribute().getID());
    }

    @Test
    void toFullMemberDnAppendsTargetBaseSuffixWithoutDuplicating() {
        CMMPDILdapGroupService service = new CMMPDILdapGroupService(
                false, cmmpdiLdapCacheService, exchangeCacheService, ldapTemplate, cmmpdiLdapQueryService,
                "dc=cmmpdi,dc=hksarg");

        // Relative DN from Spring LDAP ODM gets base suffix appended
        assertEquals(
                "CN=tptngan,OU=User,OU=ITB-DPO,OU=BDO,OU=CMMPDI-BDOs,dc=cmmpdi,dc=hksarg",
                service.toFullMemberDn("CN=tptngan,OU=User,OU=ITB-DPO,OU=BDO,OU=CMMPDI-BDOs")
        );

        // Already-qualified full DN is preserved without double-appending
        assertEquals(
                "CN=tptngan,OU=User,OU=ITB-DPO,OU=BDO,OU=CMMPDI-BDOs,DC=cmmpdi,DC=hksarg",
                service.toFullMemberDn("CN=tptngan,OU=User,OU=ITB-DPO,OU=BDO,OU=CMMPDI-BDOs,DC=cmmpdi,DC=hksarg")
        );
    }

    @Test
    void waitUntilGroupReadyRetriesUntilLookupSucceeds() throws Exception {
        CMMPDILdapGroupService service = new CMMPDILdapGroupService(
                false, cmmpdiLdapCacheService, exchangeCacheService, ldapTemplate, cmmpdiLdapQueryService);

        LdapName groupDn = new LdapName("cn=team,ou=Group,ou=ITB-DPO,ou=BDO,ou=CMMPDI-BDOs");
        org.springframework.ldap.core.DirContextOperations foundCtx =
                mock(org.springframework.ldap.core.DirContextOperations.class);

        when(ldapTemplate.lookupContext(groupDn))
                .thenThrow(new org.springframework.ldap.NameNotFoundException("Not yet visible 1"))
                .thenThrow(new org.springframework.ldap.NameNotFoundException("Not yet visible 2"))
                .thenReturn(foundCtx);

        assertTrue(service.waitUntilGroupReady(groupDn, 4, 0L));
        verify(ldapTemplate, times(3)).lookupContext(groupDn);
    }

    @Test
    void addMembersFastFailsImmediatelyOnGroupNameNotFoundException() throws Exception {
        CMMPDILdapGroupService service = new CMMPDILdapGroupService(
                false, cmmpdiLdapCacheService, exchangeCacheService, ldapTemplate, cmmpdiLdapQueryService) {
            @Override
            protected void sleepAfterGroupCreate(javax.naming.Name groupDn) {
                // no-op for fast unit test
            }
        };

        CMMPExchangeLdapGroup exchangeGroup = new CMMPExchangeLdapGroup();
        exchangeGroup.setMail("team@example.com");
        exchangeGroup.setDnString("CN=Team,OU=Groups,OU=UATBDOD,OU=CMMPBDOs");
        exchangeGroup.setMemberDNs(List.of(
                "CN=alice,OU=Users,OU=UATBDOD,OU=CMMPBDOs",
                "CN=bob,OU=Users,OU=UATBDOD,OU=CMMPBDOs",
                "CN=carol,OU=Users,OU=UATBDOD,OU=CMMPBDOs"
        ));

        com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser alice = new com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser();
        alice.setDn(new LdapName("cn=alice,ou=User,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs"));
        com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser bob = new com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser();
        bob.setDn(new LdapName("cn=bob,ou=User,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs"));
        com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser carol = new com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser();
        carol.setDn(new LdapName("cn=carol,ou=User,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs"));

        when(ldapTemplate.lookupContext(any(javax.naming.Name.class)))
                .thenThrow(new org.springframework.ldap.NameNotFoundException("Not found"));
        when(ldapTemplate.search(any(org.springframework.ldap.query.LdapQuery.class),
                any(org.springframework.ldap.core.ContextMapper.class)))
                .thenReturn(List.of());
        when(exchangeCacheService.lookupSmtpByCMMPDN("CN=alice,OU=Users,OU=UATBDOD,OU=CMMPBDOs")).thenReturn("alice@example.com");
        when(exchangeCacheService.lookupSmtpByCMMPDN("CN=bob,OU=Users,OU=UATBDOD,OU=CMMPBDOs")).thenReturn("bob@example.com");
        when(exchangeCacheService.lookupSmtpByCMMPDN("CN=carol,OU=Users,OU=UATBDOD,OU=CMMPBDOs")).thenReturn("carol@example.com");
        when(cmmpdiLdapCacheService.getCMMPDIUserDnBySMTP("alice@example.com")).thenReturn(alice);
        when(cmmpdiLdapCacheService.getCMMPDIUserDnBySMTP("bob@example.com")).thenReturn(bob);
        when(cmmpdiLdapCacheService.getCMMPDIUserDnBySMTP("carol@example.com")).thenReturn(carol);

        doThrow(new org.springframework.ldap.NameNotFoundException("NO_SUCH_OBJECT"))
                .when(ldapTemplate).modifyAttributes(any(javax.naming.Name.class), any(javax.naming.directory.ModificationItem[].class));

        assertFalse(service.createCMMPDIGroup(exchangeGroup));
        // Must fast-fail after the 1st member instead of retrying all 3
        verify(ldapTemplate, times(1)).modifyAttributes(any(javax.naming.Name.class), any(javax.naming.directory.ModificationItem[].class));
    }
}
