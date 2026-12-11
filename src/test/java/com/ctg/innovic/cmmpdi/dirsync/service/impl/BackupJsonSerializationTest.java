package com.ctg.innovic.cmmpdi.dirsync.service.impl;

import com.ctg.innovic.cmmpdi.dirsync.dto.CMMPDILdapUser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BackupJsonSerializationTest {

    @Test
    void safeBackupJsonExcludesPasswordAndJsonIgnoreFields() {
        CMMPDILdapUser user = new CMMPDILdapUser();
        user.setEmail("alice.chan@example.com");
        user.setDisplayName("Alice Chan");
        user.setPassword("SuperSecretPassword!");

        String json = CMMPDILdapQueryService.toSafeBackupJson(user);

        assertTrue(json.contains("alice.chan@example.com"));
        assertTrue(json.contains("Alice Chan"));
        assertFalse(json.contains("SuperSecretPassword!"));
        assertFalse(json.contains("\"password\""));
    }
}
