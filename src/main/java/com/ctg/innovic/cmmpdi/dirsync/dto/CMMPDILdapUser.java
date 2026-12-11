package com.ctg.innovic.cmmpdi.dirsync.dto;

import com.fasterxml.jackson.annotation.JsonGetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import org.apache.commons.lang3.StringUtils;
import org.springframework.ldap.odm.annotations.Attribute;
import org.springframework.ldap.odm.annotations.Entry;
import org.springframework.ldap.odm.annotations.Id;
import org.springframework.ldap.odm.annotations.Transient;

import javax.naming.ldap.LdapName;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Maps to standard LDAP objectClasses (e.g., inetOrgPerson or user).
 */
@Entry(objectClasses = {"top", "person", "organizationalPerson", "inetOrgPerson"})
public final class CMMPDILdapUser {

    private static final DateTimeFormatter LDAP_GENERALIZED_TIME =
            new DateTimeFormatterBuilder()
                    .appendPattern("yyyyMMddHHmmss")
                    .optionalStart()
                    .appendFraction(ChronoField.MILLI_OF_SECOND, 1, 3, true)
                    .optionalEnd()
                    .appendOffset("+HHmm", "Z")
                    .toFormatter();

    // --- Identity & Core Info ---
    private static final DateTimeFormatter LDAP_GENERALIZED_TIME_FORMATTER =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss.0'Z'").withZone(ZoneOffset.UTC);

    @Id
    @JsonIgnore
    private LdapName dn;

    @Attribute(name = "distinguishedName")
    private String distinguishedName;

    @Attribute(name = "cn")
    private String commonName;

    @Attribute(name = "sn")
    private String surname;

    @Attribute(name = "givenName")
    private String firstName;

    @Attribute(name = "displayName")
    private String displayName;

    @Attribute(name = "title")
    private String title;

    @Attribute(name = "description")
    private String description;

    // --- Contact, Location & Mail ---

    @Attribute(name = "mail")
    private String email;

    @Attribute(name = "proxyAddresses")
    private String proxyAddresses;

    @Attribute(name = "hideFromAddressLists")
    private String hideFromAddressLists;

    @Attribute(name = "telephoneNumber")
    private String telephoneNumber;

    @Attribute(name = "physicalDeliveryOfficeName")
    private String physicalDeliveryOfficeName;

    @Attribute(name = "homeDirectory")
    private String homeDirectory;

    @Attribute(name = "countryCode")
    private String countryCode;

    @Attribute(name = "houseIdentifier")
    private String houseIdentifier;

    @Attribute(name = "department")
    private String department;

    @Attribute(name = "postOfficeBox")
    private String postOfficeBox;

    @Attribute(name = "homePhone")
    private String homePhone;

    @Attribute(name = "pager")
    private String pager;

    @Attribute(name = "wWWHomePage")
    private String wWWHomePage;

    @Attribute(name = "memberOf")
    private List<String> memberOf;

    // --- Security & Certificates ---

    @JsonIgnore
    @Attribute(name = "userPassword")
    private String password;

    @Attribute(name = "gCert;binary", type = Attribute.Type.BINARY)
    private byte[] gCert;

    @Attribute(name = "userCert;binary", type = Attribute.Type.BINARY)
    private byte[] userCert;

    @Attribute(name = "userCert17;binary", type = Attribute.Type.BINARY)
    private byte[] userCert17;

    @Attribute(name = "userCert18;binary", type = Attribute.Type.BINARY)
    private byte[] userCert18;

    // --- Extension Attributes & Timestamps ---

    @Attribute(name = "extensionAttribute1")
    private String extensionAttribute1;

    @Attribute(name = "extensionAttribute3")
    private String extensionAttribute3;

    @Attribute(name = "extensionAttribute4")
    private String extensionAttribute4;

    @Attribute(name = "extensionAttribute5")
    private String extensionAttribute5;

    @Attribute(name = "extensionAttribute7")
    private String extensionAttribute7;

    @Attribute(name = "extensionAttribute10")
    private String extensionAttribute10;

    @Attribute(name = "extensionAttribute11")
    private String extensionAttribute11;

    @Attribute(name = "extensionAttribute12")
    private String extensionAttribute12;

    @Attribute(name = "whenCreated")
    private String whenCreated;

    @Attribute(name = "whenChanged")
    private String whenChanged;

    @Transient
    private String bdCode;

    // --- Convenience & Timestamp Helpers ---

    @JsonIgnore
    public boolean isHiddenFromAddressLists() {
        return "TRUE".equalsIgnoreCase(this.hideFromAddressLists);
    }

    public void setHiddenFromAddressLists(boolean hidden) {
        this.hideFromAddressLists = hidden ? "TRUE" : "FALSE";
    }

    @JsonIgnore
    public Instant getWhenCreatedInstant() {
        return safeParseLdapTimestamp(whenCreated);
    }

    @JsonIgnore
    public Instant getWhenChangedInstant() {
        return safeParseLdapTimestamp(whenChanged);
    }

    private static Instant safeParseLdapTimestamp(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return ZonedDateTime.parse(raw, LDAP_GENERALIZED_TIME).toInstant();
        } catch (Exception e) {
            return Instant.now();
        }
    }

    public void setWhenCreated(Instant whenCreated) {
        this.whenCreated = formatLdapTimestamp(whenCreated);
    }

    public void setWhenChanged(Instant whenChanged) {
        this.whenChanged = formatLdapTimestamp(whenChanged);
    }

    private static String formatLdapTimestamp(Instant instant) {
        return instant != null ? LDAP_GENERALIZED_TIME_FORMATTER.format(instant) : null;
    }

    // --- Getters & Setters ---

    /**
     * Exposes the DN as a clean String in JSON output: "dn": "CN=a1chanchansitcmmpdi,OU=..."
     */
    @JsonGetter("dn")
    public String getDn() {
        return dn != null ? dn.toString() : null;
    }

    @JsonIgnore
    public LdapName getRealDn() {
        return dn;
    }

    public void setDn(LdapName dn) {
        this.dn = dn;
    }

    public String getDistinguishedName() {
        return distinguishedName;
    }

    public void setDistinguishedName(String distinguishedName) {
        this.distinguishedName = distinguishedName;
    }

    public String getCommonName() {
        return commonName;
    }

    public void setCommonName(String commonName) {
        this.commonName = commonName;
    }

    public String getSurname() {
        return surname;
    }

    public void setSurname(String surname) {
        this.surname = surname;
    }

    public String getFirstName() {
        return firstName;
    }

    public void setFirstName(String firstName) {
        this.firstName = firstName;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getEmail() {
        return StringUtils.lowerCase(email, Locale.ROOT);
    }

    public void setEmail(String email) {
        this.email = email;
    }

    public String getProxyAddresses() {
        return proxyAddresses;
    }

    public void setProxyAddresses(String proxyAddresses) {
        this.proxyAddresses = proxyAddresses;
    }

    public String getHideFromAddressLists() {
        return hideFromAddressLists;
    }

    public void setHideFromAddressLists(String hideFromAddressLists) {
        this.hideFromAddressLists = hideFromAddressLists;
    }

    public String getTelephoneNumber() {
        return telephoneNumber;
    }

    public void setTelephoneNumber(String telephoneNumber) {
        this.telephoneNumber = telephoneNumber;
    }

    public String getPhysicalDeliveryOfficeName() {
        return physicalDeliveryOfficeName;
    }

    public void setPhysicalDeliveryOfficeName(String physicalDeliveryOfficeName) {
        this.physicalDeliveryOfficeName = physicalDeliveryOfficeName;
    }

    public String getHomeDirectory() {
        return homeDirectory;
    }

    public void setHomeDirectory(String homeDirectory) {
        this.homeDirectory = homeDirectory;
    }

    public String getCountryCode() {
        return countryCode;
    }

    public void setCountryCode(String countryCode) {
        this.countryCode = countryCode;
    }

    public String getHouseIdentifier() {
        return houseIdentifier;
    }

    public void setHouseIdentifier(String houseIdentifier) {
        this.houseIdentifier = houseIdentifier;
    }

    public String getDepartment() {
        return department;
    }

    public void setDepartment(String department) {
        this.department = department;
    }

    public String getPostOfficeBox() {
        return postOfficeBox;
    }

    public void setPostOfficeBox(String postOfficeBox) {
        this.postOfficeBox = postOfficeBox;
    }

    public String getHomePhone() {
        return homePhone;
    }

    public void setHomePhone(String homePhone) {
        this.homePhone = homePhone;
    }

    public String getPager() {
        return pager;
    }

    public void setPager(String pager) {
        this.pager = pager;
    }

    public String getwWWHomePage() {
        return wWWHomePage;
    }

    public void setwWWHomePage(String wWWHomePage) {
        this.wWWHomePage = wWWHomePage;
    }

    public List<String> getMemberOf() {
        return memberOf;
    }

    public void setMemberOf(List<String> memberOf) {
        this.memberOf = memberOf;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public byte[] getUserCert() {
        return userCert;
    }

    public byte[] getgCert() {
        return gCert;
    }

    public void setUserCert(byte[] userCert) {
        this.userCert = userCert;
    }

    public void setgCert(byte[] gCert) {
        this.gCert = gCert;
    }

    public byte[] getUserCert17() {
        return userCert17;
    }

    public byte[] getUserCert18() {
        return userCert18;
    }

    public void setUserCert17(byte[] userCert17) {
        this.userCert17 = userCert17;
    }

    public void setUserCert18(byte[] userCert18) {
        this.userCert18 = userCert18;
    }

    public String getExtensionAttribute1() {

        if (extensionAttribute1 == null || extensionAttribute1.isBlank() || "null".equalsIgnoreCase(extensionAttribute1.trim())) {
            return "0";
        }

        return extensionAttribute1.trim();
    }

    public void setExtensionAttribute1(String extensionAttribute1) {
        this.extensionAttribute1 = extensionAttribute1;
    }

    public String getExtensionAttribute3() {
        if (extensionAttribute3 == null || extensionAttribute3.isBlank() || "null".equalsIgnoreCase(extensionAttribute3.trim())) {
            return "3";
        }

        return extensionAttribute3.trim();
    }

    public void setExtensionAttribute3(String extensionAttribute3) {
        this.extensionAttribute3 = extensionAttribute3;
    }

    public String getExtensionAttribute4() {
        return extensionAttribute4;
    }

    public void setExtensionAttribute4(String extensionAttribute4) {
        this.extensionAttribute4 = extensionAttribute4;
    }

    public String getExtensionAttribute5() {
        return extensionAttribute5;
    }

    public void setExtensionAttribute5(String extensionAttribute5) {
        this.extensionAttribute5 = extensionAttribute5;
    }

    public String getExtensionAttribute7() {
        if (extensionAttribute7 == null || extensionAttribute7.isBlank() || "null".equalsIgnoreCase(extensionAttribute7.trim())) {
            return null;
        }

        return extensionAttribute7.trim();
    }

    public void setExtensionAttribute7(String extensionAttribute7) {
        this.extensionAttribute7 = extensionAttribute7;
    }

    public String getExtensionAttribute10() {
        return extensionAttribute10;
    }

    public void setExtensionAttribute10(String extensionAttribute10) {
        this.extensionAttribute10 = extensionAttribute10;
    }

    public String getExtensionAttribute11() {
        return extensionAttribute11;
    }

    public void setExtensionAttribute11(String extensionAttribute11) {
        this.extensionAttribute11 = extensionAttribute11;
    }

    public String getExtensionAttribute12() {
        return extensionAttribute12;
    }

    public void setExtensionAttribute12(String extensionAttribute12) {
        this.extensionAttribute12 = extensionAttribute12;
    }

    public String getWhenCreated() {
        return whenCreated;
    }

    public String getWhenChanged() {
        return whenChanged;
    }

    public String getBdCode() {
        return bdCode;
    }

    public void setBdCode(String bdCode) {
        this.bdCode = bdCode;
    }

    // --- Equality ---

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        CMMPDILdapUser that = (CMMPDILdapUser) o;

        if (this.email == null || that.email == null) {
            return Objects.equals(this.email, that.email);
        }
        return this.email.equalsIgnoreCase(that.email);
    }

    @Override
    public int hashCode() {
        return Objects.hash(email != null ? email.toLowerCase(Locale.ROOT) : null);
    }
}