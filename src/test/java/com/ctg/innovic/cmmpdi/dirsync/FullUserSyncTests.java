package com.ctg.innovic.cmmpdi.dirsync;

import com.ctg.innovic.cmmpdi.dirsync.config.PropertiesCmmpSync;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser;
import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPExchangeLdapUser;
import com.ctg.innovic.cmmpdi.dirsync.runner.FullSyncCMMP2CMMPDIRunner;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPCacheService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapCacheService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapGroupService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapQueryService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPDILdapUserService;
import com.ctg.innovic.cmmpdi.dirsync.service.impl.CMMPLdapQueryService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.ldap.core.DirContextAdapter;
import org.springframework.ldap.core.LdapTemplate;

import javax.naming.ldap.LdapName;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class FullUserSyncTests {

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
    void hideFromAddressListsDefaultsToFalseWhenUnset() {
        CMMPExchangeLdapUser user = new CMMPExchangeLdapUser();
        assertEquals("FALSE", user.getMsExchHideFromAddressLists());

        user.setMsExchHideFromAddressLists("false");
        assertEquals("FALSE", user.getMsExchHideFromAddressLists());

        user.setMsExchHideFromAddressLists("true");
        assertEquals("TRUE", user.getMsExchHideFromAddressLists());

        user.setMsExchHideFromAddressLists(" TRUE ");
        assertEquals("TRUE", user.getMsExchHideFromAddressLists());
    }

    @Test
    void extensionAttribute7ReturnsNullWhenUnsetInCmmpdiUser() {
        CMMPDILdapUser user = new CMMPDILdapUser();
        assertNull(user.getExtensionAttribute7());

        user.setExtensionAttribute7("   ");
        assertNull(user.getExtensionAttribute7());

        user.setExtensionAttribute7("null");
        assertNull(user.getExtensionAttribute7());

        user.setExtensionAttribute7("1");
        assertEquals("1", user.getExtensionAttribute7());
    }

    @Test
    void fullUserUpdatesMixedCaseEmailAndIsolatesFailures() throws Exception {
        PropertiesCmmpSync props = new PropertiesCmmpSync();
        props.getBases().add("OU=UATBDOD,OU=CMMPBDOs");

        CMMPExchangeLdapUser mixedCaseExisting = new CMMPExchangeLdapUser();
        mixedCaseExisting.setMail("Alice.Chan@example.com");
        mixedCaseExisting.setDnString("CN=alice,OU=Users,OU=UATBDOD,OU=CMMPBDOs");

        CMMPExchangeLdapUser failingNewUser = new CMMPExchangeLdapUser();
        failingNewUser.setMail("bob.lee@example.com");
        failingNewUser.setDnString("CN=bob,OU=Users,OU=UATBDOD,OU=CMMPBDOs");

        CMMPExchangeLdapUser healthyNewUser = new CMMPExchangeLdapUser();
        healthyNewUser.setMail("carol.ng@example.com");
        healthyNewUser.setDnString("CN=carol,OU=Users,OU=UATBDOD,OU=CMMPBDOs");

        CMMPDILdapUser existingDiUser = new CMMPDILdapUser();
        existingDiUser.setEmail("alice.chan@example.com");

        when(exchangeLdapQueryService.getAllUserUnderOU("OU=Users,OU=UATBDOD,OU=CMMPBDOs"))
                .thenReturn(List.of(mixedCaseExisting, failingNewUser, healthyNewUser));
        when(cmmpdiLdapUserService.getAllUserUnderParamOU("OU=User,OU=UATBDOD,OU=BDO,OU=CMMPDI-BDOs"))
                .thenReturn(List.of(existingDiUser));

        when(cmmpdiLdapUserService.createOrUpdateCMMPDIUser(failingNewUser))
                .thenThrow(new RuntimeException("Simulated LDAP failure"));
        when(cmmpdiLdapUserService.createOrUpdateCMMPDIUser(healthyNewUser)).thenReturn(true);
        when(cmmpdiLdapUserService.createOrUpdateCMMPDIUser(mixedCaseExisting)).thenReturn(true);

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

        assertDoesNotThrow(() -> runner.run(new DefaultApplicationArguments("--full-user")));

        verify(cmmpdiLdapCacheService).initCMMPDIBDO();
        verify(cmmpdiLdapUserService).createOrUpdateCMMPDIUser(failingNewUser);
        verify(cmmpdiLdapUserService).createOrUpdateCMMPDIUser(healthyNewUser);
        verify(cmmpdiLdapUserService).createOrUpdateCMMPDIUser(mixedCaseExisting);
    }

    @Test
    void createUserSetsTargetDistinguishedNameAndOuPath() throws Exception {
        CMMPDILdapUserService service = new CMMPDILdapUserService(
                false, ldapTemplate, cmmpdiLdapCacheService, cmmpdiLdapQueryService);

        CMMPExchangeLdapUser exchangeUser = new CMMPExchangeLdapUser();
        exchangeUser.setMail("alice.chan@example.com");
        exchangeUser.setDisplayName("Alice Chan");
        exchangeUser.setDnString("CN=alice,OU=Users,OU=UATBDOD,OU=CMMPBDOs");

        when(cmmpdiLdapCacheService.getCMMPDIUserDnBySMTP("alice.chan@example.com")).thenReturn(null);
        when(cmmpdiLdapCacheService.getCMMPDIGroupDnBySMTP("alice.chan@example.com")).thenReturn(null);

        boolean created = service.createOrUpdateCMMPDIUser(exchangeUser);
        assertTrue(created);

        ArgumentCaptor<DirContextAdapter> contextCaptor = ArgumentCaptor.forClass(DirContextAdapter.class);
        // bind is called for parent OUs + the user entry itself; the last bind is the user
        verify(ldapTemplate, atLeastOnce()).bind(contextCaptor.capture());

        List<DirContextAdapter> boundContexts = contextCaptor.getAllValues();
        DirContextAdapter userContext = boundContexts.get(boundContexts.size() - 1);

        String expectedDn = "cn=alice.chan,ou=UATBDOD,ou=User,ou=BDO,ou=CMMPDI-BDOs";
        assertEquals(expectedDn, userContext.getDn().toString());
        assertEquals(expectedDn, userContext.getStringAttribute("distinguishedName"));
        assertArrayEquals(
                new String[]{
                        "/",
                        "/CMMPDI-BDOs",
                        "/CMMPDI-BDOs/BDO",
                        "/CMMPDI-BDOs/BDO/User",
                        "/CMMPDI-BDOs/BDO/User/UATBDOD"
                },
                userContext.getStringAttributes("ouPath")
        );
    }

    @Test
    void updateSkipsUserWithExtensionAttribute3GreaterOrEqual4() throws Exception {
        CMMPDILdapUserService service = new CMMPDILdapUserService(
                false, ldapTemplate, cmmpdiLdapCacheService, cmmpdiLdapQueryService);

        CMMPExchangeLdapUser exchangeUser = new CMMPExchangeLdapUser();
        exchangeUser.setMail("native.di@example.com");
        exchangeUser.setDisplayName("Changed Name");

        CMMPDILdapUser diUser = new CMMPDILdapUser();
        diUser.setDn(new LdapName("cn=native.di,ou=User,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs"));
        diUser.setEmail("native.di@example.com");
        diUser.setExtensionAttribute3("4");

        when(cmmpdiLdapCacheService.getCMMPDIUserDnBySMTP("native.di@example.com")).thenReturn(diUser);

        assertTrue(service.createOrUpdateCMMPDIUser(exchangeUser));
        verifyNoInteractions(ldapTemplate);
    }

    @Test
    void skipsBlankSmtpAddress() throws Exception {
        CMMPDILdapUserService service = new CMMPDILdapUserService(
                false, ldapTemplate, cmmpdiLdapCacheService, cmmpdiLdapQueryService);

        CMMPExchangeLdapUser blankUser = new CMMPExchangeLdapUser();
        blankUser.setMail("   ");

        assertFalse(service.createOrUpdateCMMPDIUser(blankUser));
        verifyNoInteractions(ldapTemplate);
    }

    @Test
    void updateSyncsExtendedContactAndExtensionAttributes() throws Exception {
        CMMPDILdapUserService service = new CMMPDILdapUserService(
                false, ldapTemplate, cmmpdiLdapCacheService, cmmpdiLdapQueryService);

        CMMPExchangeLdapUser exchangeUser = new CMMPExchangeLdapUser();
        exchangeUser.setMail("alice.chan@example.com");
        exchangeUser.setDescription("New Desc");
        exchangeUser.setDepartment("IT");
        exchangeUser.setPostOfficeBox("PO Box 123");
        exchangeUser.setHomePhone("23456789");
        exchangeUser.setPager("98765432");
        exchangeUser.setwWWHomePage("https://example.com");
        exchangeUser.setCountryCode(344);
        exchangeUser.setExtensionAttribute4("ea4");
        exchangeUser.setExtensionAttribute5("ea5");
        exchangeUser.setExtensionAttribute10("ea10");
        exchangeUser.setExtensionAttribute11("ea11");
        exchangeUser.setExtensionAttribute12("ea12");

        CMMPDILdapUser diUser = new CMMPDILdapUser();
        diUser.setDn(new LdapName("cn=alice.chan,ou=User,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs"));
        diUser.setEmail("alice.chan@example.com");
        diUser.setExtensionAttribute3("3");

        when(cmmpdiLdapCacheService.getCMMPDIUserDnBySMTP("alice.chan@example.com")).thenReturn(diUser);

        assertTrue(service.createOrUpdateCMMPDIUser(exchangeUser));

        ArgumentCaptor<javax.naming.directory.ModificationItem[]> modsCaptor =
                ArgumentCaptor.forClass(javax.naming.directory.ModificationItem[].class);
        verify(ldapTemplate).modifyAttributes(any(javax.naming.Name.class), modsCaptor.capture());

        java.util.Set<String> modifiedAttrs = java.util.Arrays.stream(modsCaptor.getValue())
                .map(m -> m.getAttribute().getID())
                .collect(java.util.stream.Collectors.toSet());

        assertTrue(modifiedAttrs.contains("description"));
        assertTrue(modifiedAttrs.contains("department"));
        assertTrue(modifiedAttrs.contains("postOfficeBox"));
        assertTrue(modifiedAttrs.contains("homePhone"));
        assertTrue(modifiedAttrs.contains("pager"));
        assertTrue(modifiedAttrs.contains("wWWHomePage"));
        assertTrue(modifiedAttrs.contains("countryCode"));
        assertTrue(modifiedAttrs.contains("extensionAttribute4"));
        assertTrue(modifiedAttrs.contains("extensionAttribute5"));
        assertTrue(modifiedAttrs.contains("extensionAttribute10"));
        assertTrue(modifiedAttrs.contains("extensionAttribute11"));
        assertTrue(modifiedAttrs.contains("extensionAttribute12"));
    }

    @Test
    void fullUserDeletesRemovedExchangeUsersButPreservesDiNativeUsers() throws Exception {
        PropertiesCmmpSync props = new PropertiesCmmpSync();
        props.getBases().add("OU=UATBDOD,OU=CMMPBDOs");

        CMMPDILdapUser deletedFromExchange = new CMMPDILdapUser();
        deletedFromExchange.setDn(new LdapName("cn=gone,ou=User,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs"));
        deletedFromExchange.setEmail("Gone.User@example.com");
        deletedFromExchange.setExtensionAttribute3("3");

        CMMPDILdapUser diNativeUser = new CMMPDILdapUser();
        diNativeUser.setDn(new LdapName("cn=native,ou=User,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs"));
        diNativeUser.setEmail("native.di@example.com");
        diNativeUser.setExtensionAttribute3("4");

        when(exchangeLdapQueryService.getAllUserUnderOU("OU=Users,OU=UATBDOD,OU=CMMPBDOs"))
                .thenReturn(List.of());
        when(cmmpdiLdapUserService.getAllUserUnderParamOU("OU=User,OU=UATBDOD,OU=BDO,OU=CMMPDI-BDOs"))
                .thenReturn(List.of(deletedFromExchange, diNativeUser));
        when(cmmpdiLdapUserService.deleteCMMPDIBDOUser(deletedFromExchange)).thenReturn(true);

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

        runner.run(new DefaultApplicationArguments("--full-user"));

        verify(cmmpdiLdapUserService).deleteCMMPDIBDOUser(deletedFromExchange);
        verify(cmmpdiLdapUserService, never()).deleteCMMPDIBDOUser(diNativeUser);
    }

    @Test
    void deleteCmmpdiBdoUserBacksUpUnbindsAndEvictsCache() throws Exception {
        CMMPDILdapUserService service = new CMMPDILdapUserService(
                false, ldapTemplate, cmmpdiLdapCacheService, cmmpdiLdapQueryService);

        CMMPDILdapUser target = new CMMPDILdapUser();
        target.setDn(new LdapName("cn=gone,ou=User,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs"));
        target.setEmail("gone@example.com");
        target.setExtensionAttribute3("3");

        when(cmmpdiLdapQueryService.deleteCMMPDIBDOObjectByUser(target)).thenReturn(true);

        assertTrue(service.deleteCMMPDIBDOUser(target));
        verify(cmmpdiLdapQueryService).deleteCMMPDIBDOObjectByUser(target);
        verify(cmmpdiLdapCacheService).removeUserCache(target);
    }

    @Test
    void deleteCmmpdiBdoUserRespectsDryRunAndSkipsDiNative() throws Exception {
        CMMPDILdapUserService dryRunService = new CMMPDILdapUserService(
                true, ldapTemplate, cmmpdiLdapCacheService, cmmpdiLdapQueryService);

        CMMPDILdapUser syncedUser = new CMMPDILdapUser();
        syncedUser.setDn(new LdapName("cn=gone,ou=User,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs"));
        syncedUser.setEmail("gone@example.com");
        syncedUser.setExtensionAttribute3("3");

        assertTrue(dryRunService.deleteCMMPDIBDOUser(syncedUser));
        verifyNoInteractions(cmmpdiLdapQueryService);

        CMMPDILdapUser diNative = new CMMPDILdapUser();
        diNative.setDn(new LdapName("cn=native,ou=User,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs"));
        diNative.setEmail("native@example.com");
        diNative.setExtensionAttribute3("4");

        CMMPDILdapUserService liveService = new CMMPDILdapUserService(
                false, ldapTemplate, cmmpdiLdapCacheService, cmmpdiLdapQueryService);
        assertFalse(liveService.deleteCMMPDIBDOUser(diNative));
        verifyNoInteractions(cmmpdiLdapQueryService);
    }

    @Test
    void updateReadsAndPreservesTargetMemberOfWhenAttributesChange() throws Exception {
        CMMPDILdapUserService service = new CMMPDILdapUserService(
                false, ldapTemplate, cmmpdiLdapCacheService, cmmpdiLdapQueryService);

        CMMPExchangeLdapUser exchangeUser = new CMMPExchangeLdapUser();
        exchangeUser.setMail("alice.chan@example.com");
        exchangeUser.setTitle("Senior Engineer");
        // Source memberOf should NOT overwrite target memberOf
        exchangeUser.setMemberOf(List.of("CN=SourceOnlyGroup,OU=Groups,OU=CMMPBDOs"));

        LdapName targetDn = new LdapName("cn=alice.chan,ou=User,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs");
        CMMPDILdapUser diUser = new CMMPDILdapUser();
        diUser.setDn(targetDn);
        diUser.setEmail("alice.chan@example.com");
        diUser.setTitle("Engineer");
        diUser.setExtensionAttribute3("3");

        org.springframework.ldap.core.DirContextOperations targetCtx =
                mock(org.springframework.ldap.core.DirContextOperations.class);
        when(targetCtx.getStringAttributes("memberOf")).thenReturn(new String[]{
                "cn=TargetGroup1,ou=Group,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs",
                "cn=TargetGroup2,ou=Group,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs"
        });
        when(ldapTemplate.lookupContext(targetDn)).thenReturn(targetCtx);
        when(cmmpdiLdapCacheService.getCMMPDIUserDnBySMTP("alice.chan@example.com")).thenReturn(diUser);

        assertTrue(service.createOrUpdateCMMPDIUser(exchangeUser));

        ArgumentCaptor<javax.naming.directory.ModificationItem[]> modsCaptor =
                ArgumentCaptor.forClass(javax.naming.directory.ModificationItem[].class);
        verify(ldapTemplate).lookupContext(targetDn);
        verify(ldapTemplate).modifyAttributes(eq(targetDn), modsCaptor.capture());

        javax.naming.directory.ModificationItem titleMod = java.util.Arrays.stream(modsCaptor.getValue())
                .filter(m -> "title".equals(m.getAttribute().getID()))
                .findFirst()
                .orElseThrow();
        assertEquals("Senior Engineer", titleMod.getAttribute().get());

        javax.naming.directory.ModificationItem memberOfMod = java.util.Arrays.stream(modsCaptor.getValue())
                .filter(m -> "memberOf".equals(m.getAttribute().getID()))
                .findFirst()
                .orElseThrow();
        assertEquals(2, memberOfMod.getAttribute().size());
        assertEquals("cn=TargetGroup1,ou=Group,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs", memberOfMod.getAttribute().get(0));
        assertEquals("cn=TargetGroup2,ou=Group,ou=UATBDOD,ou=BDO,ou=CMMPDI-BDOs", memberOfMod.getAttribute().get(1));
    }

    @Test
    void telephoneSyntaxValidationSkipsInvalidValuesAndPreservesValidOnes() throws Exception {
        assertTrue(CMMPDILdapUserService.isValidApacheDsTelephoneNumber("+852 2345-6789"));
        assertTrue(CMMPDILdapUserService.isValidApacheDsTelephoneNumber("(852) 2345 6789"));
        assertTrue(CMMPDILdapUserService.isValidApacheDsTelephoneNumber("23456789"));
        assertFalse(CMMPDILdapUserService.isValidApacheDsTelephoneNumber("(DAA)221"));
        assertFalse(CMMPDILdapUserService.isValidApacheDsTelephoneNumber("N/A"));
        assertFalse(CMMPDILdapUserService.isValidApacheDsTelephoneNumber("---"));

        CMMPDILdapUserService service = new CMMPDILdapUserService(
                false, ldapTemplate, cmmpdiLdapCacheService, cmmpdiLdapQueryService);

        CMMPExchangeLdapUser exchangeUser = new CMMPExchangeLdapUser();
        exchangeUser.setMail("akkwong@ogcio.gov.hk");
        exchangeUser.setDisplayName("Andy KK WONG/DPO");
        exchangeUser.setDnString("CN=akkwong,OU=Users,OU=ITB-DPO,OU=CMMPBDOs");
        exchangeUser.setTelephoneNumber("+852 2345-6789");
        exchangeUser.setHomePhone("Ext 100");
        exchangeUser.setPager("(DAA)221");

        when(cmmpdiLdapCacheService.getCMMPDIUserDnBySMTP("akkwong@ogcio.gov.hk")).thenReturn(null);
        when(cmmpdiLdapCacheService.getCMMPDIGroupDnBySMTP("akkwong@ogcio.gov.hk")).thenReturn(null);

        assertTrue(service.createOrUpdateCMMPDIUser(exchangeUser));

        ArgumentCaptor<DirContextAdapter> contextCaptor = ArgumentCaptor.forClass(DirContextAdapter.class);
        verify(ldapTemplate, atLeastOnce()).bind(contextCaptor.capture());
        DirContextAdapter userContext = contextCaptor.getAllValues().get(contextCaptor.getAllValues().size() - 1);

        assertEquals("+852 2345-6789", userContext.getStringAttribute("telephoneNumber"));
        assertNull(userContext.getStringAttribute("homePhone"), "Invalid homePhone should be skipped");
        assertNull(userContext.getStringAttribute("pager"), "Invalid pager '(DAA)221' should be skipped");
    }

    @Test
    void cnCollisionRetriesBindWithFourDigitRandomSuffixWhenMailIsUnique() throws Exception {
        CMMPDILdapUserService service = new CMMPDILdapUserService(
                false, ldapTemplate, cmmpdiLdapCacheService, cmmpdiLdapQueryService);

        CMMPExchangeLdapUser exchangeUser = new CMMPExchangeLdapUser();
        exchangeUser.setMail("etkleung@digitalpolicy.gov.hk");
        exchangeUser.setDisplayName("Eric TK LEUNG/DPO");
        exchangeUser.setDnString("CN=Eric_TK_LEUNG_66133,OU=Users,OU=ITB-DPO,OU=CMMPBDOs");

        when(cmmpdiLdapCacheService.getCMMPDIUserDnBySMTP("etkleung@digitalpolicy.gov.hk")).thenReturn(null);
        when(cmmpdiLdapCacheService.getCMMPDIGroupDnBySMTP("etkleung@digitalpolicy.gov.hk")).thenReturn(null);
        when(ldapTemplate.lookupContext(any(javax.naming.Name.class)))
                .thenThrow(new org.springframework.ldap.NameNotFoundException("Not found"));
        when(ldapTemplate.search(
                any(org.springframework.ldap.query.LdapQuery.class),
                any(org.springframework.ldap.core.ContextMapper.class)))
                .thenReturn(List.of());

        java.util.List<DirContextAdapter> boundUserContexts = new java.util.ArrayList<>();
        doAnswer(inv -> {
            DirContextAdapter ctx = inv.getArgument(0);
            String dnStr = ctx.getDn().toString();
            if (dnStr.startsWith("cn=etkleung,")) {
                throw new org.springframework.ldap.NameAlreadyBoundException(
                        new javax.naming.NameAlreadyBoundException("entry already exists"));
            }
            if (dnStr.startsWith("cn=etkleung_")) {
                boundUserContexts.add(ctx);
            }
            return null;
        }).when(ldapTemplate).bind(any(org.springframework.ldap.core.DirContextOperations.class));

        assertTrue(service.createOrUpdateCMMPDIUser(exchangeUser));
        assertEquals(1, boundUserContexts.size());

        DirContextAdapter retried = boundUserContexts.get(0);
        String newCn = retried.getStringAttribute("cn");
        assertTrue(newCn.matches("^etkleung_\\d{4}$"), "Expected etkleung_XXXX but got: " + newCn);
        assertTrue(retried.getDn().toString().startsWith("cn=" + newCn + ","));
        assertEquals(retried.getDn().toString(), retried.getStringAttribute("distinguishedName"));
        assertEquals("etkleung@digitalpolicy.gov.hk", retried.getStringAttribute("mail"));
    }
}
