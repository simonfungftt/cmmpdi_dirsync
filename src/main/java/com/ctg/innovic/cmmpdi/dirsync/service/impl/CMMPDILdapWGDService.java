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
     * Fetch WGD users which smtp address matches searchKey
     * @param searchKey
     * @return
     */
    private List<CMMPDILdapUser> getWGDUserInWGDOU(@NotNull String searchKey) {

        List<CMMPDILdapUser> _result = new ArrayList<>();

        String _lowerCaseSearchKey = searchKey.toLowerCase(Locale.ROOT);

        for ( CMMPDILdapUser _user : this.cmmpdiLdapCacheService.getWGDUsersFromWGDFromCache() ) {

            String _email = StringUtils.trimToEmpty(_user.getEmail());

            if ( _email.toLowerCase().startsWith(_lowerCaseSearchKey) ) {
                _result.add(_user);
            }
        }

        return _result;
    }


    /**
     * Fetch WGD users which smtp address matches searchKey
     * @param searchKey
     * @return
     */
    private List<CMMPDILdapGroup> getWGDGroupInWGDOU(@NotNull String searchKey) {

        List<CMMPDILdapGroup> _result = new ArrayList<>();

        String _lowerCaseSearchKey = searchKey.toLowerCase(Locale.ROOT);

        for ( CMMPDILdapGroup _group : this.cmmpdiLdapCacheService.getWGDGroupsFromWGDFromCache() ) {

            String _email = StringUtils.trimToEmpty(_group.getEmail());

            if ( _email.toLowerCase().startsWith(_lowerCaseSearchKey) ) {
                _result.add(_group);
            }
        }

        return _result;
    }


    /**
     * Fetch BDO users (whcih should be in WGD) which smtp address matches searchKey
     * @param searchKey
     * @return
     */
    private List<CMMPDILdapUser> getWGDUserInBDOOU(@NotNull String searchKey) {

        List<CMMPDILdapUser> _result = new ArrayList<>();

        String _lowerCaseSearchKey = searchKey.toLowerCase(Locale.ROOT);

        for ( CMMPDILdapUser _user : this.cmmpdiLdapCacheService.getAllBDOUsersFromBDOFromCache() ) {

            String _email = StringUtils.trimToEmpty(_user.getEmail());

            if ( _email.toLowerCase().startsWith( _lowerCaseSearchKey ) ) {
                // Only populated to WGD if marked to be so, and not hidden from address book
                if ( "1".equals(_user.getExtensionAttribute7()) && !_user.isHiddenFromAddressLists()) {
                    _result.add(_user);
                }
            }
        }

        return _result;
    }


    private List<CMMPDILdapGroup> getWGDGroupInBDOOU(@NotNull String searchKey) {

        List<CMMPDILdapGroup> _result = new ArrayList<>();

        String _lowerCaseSearchKey = searchKey.toLowerCase(Locale.ROOT);

        for ( CMMPDILdapGroup _group : this.cmmpdiLdapCacheService.getAllBDOGroupsFromBDOFromCache() ) {

            String _email = StringUtils.trimToEmpty(_group.getEmail());

            if ( _email.toLowerCase().startsWith( _lowerCaseSearchKey ) ) {
                // Only populated to WGD if marked to be so, and not hidden from address book
                if ( "1".equals(_group.getExtensionAttribute7()) && !_group.isHiddenFromAddressLists()) {
                    _result.add(_group);
                    logger.log(Level.DEBUG, "in getWGDGroupInBDOOU, " + _group.getEmail());
                }
            }
        }

        return _result;
    }


    protected void syncWGDUserBySearchKey(String pSearchKey) throws NamingException {

        String _logMessage = Constants.Logging.ENTERING + LogUtils.getCurrentClassName() + "." + LogUtils.getCurrentMethodName();
        logger.log(Level.TRACE, _logMessage);

        List<CMMPDILdapUser> _bdoUsers = getWGDUserInBDOOU(pSearchKey);

        List<CMMPDILdapUser> _wgdUsers = getWGDUserInWGDOU(pSearchKey);

        List<CMMPDILdapUser> _inWGDButNotInBDO = (List<CMMPDILdapUser>) CollectionUtils.subtract(_wgdUsers, _bdoUsers);
        List<CMMPDILdapUser> _inBDOButNotInWGD = (List<CMMPDILdapUser>) CollectionUtils.subtract(_bdoUsers, _wgdUsers);
        List<CMMPDILdapUser> unionUserList = new ArrayList<>(CollectionUtils.intersection(_bdoUsers, _wgdUsers));

        if (!_bdoUsers.isEmpty() || !_wgdUsers.isEmpty()) {
            logger.debug("WGD user bucket '{}': bdo={}, wgd={}, toDelete={}, toAdd={}, inBoth={}, dryRun={}",
                    LogUtils.sanitize(pSearchKey), _bdoUsers.size(), _wgdUsers.size(),
                    _inWGDButNotInBDO.size(), _inBDOButNotInWGD.size(), unionUserList.size(), executionDryrun);
        }

        for ( CMMPDILdapUser wgdUser : _inWGDButNotInBDO ){
            _logMessage = LogUtils.sanitize(wgdUser.getEmail()) + " could not be found in BDO OUs, removing WGD user by DN " + LogUtils.sanitize(wgdUser.getDn());
            logger.log(Level.INFO, _logMessage);
            this.cmmpdiLdapUserService.deleteCMMPDIUserByDN(wgdUser);
        }

        for ( CMMPDILdapUser bdoUser : _inBDOButNotInWGD ){
            _logMessage = LogUtils.sanitize(bdoUser.getEmail()) + " could not be found in WGD OUs, adding BDO user into WGD";
            logger.log(Level.INFO, _logMessage);
            this.cmmpdiLdapUserService.createWGDCMMPDIUser(bdoUser);
        }

        for ( CMMPDILdapUser bdoUser : unionUserList ){
            _logMessage = LogUtils.sanitize(bdoUser.getEmail()) + " found in both BDO and WGD OU, updating from BDO";
            logger.log(Level.INFO, _logMessage);
            //this.cmmpdiLdapUserService.createWGDCMMPDIUser(bdoUser);
        }
    }


    protected void syncWGDGroupBySearchKey(String pSearchKey) throws InvalidNameException {

        logEntering();

        List<CMMPDILdapGroup> _bdoGroups = getWGDGroupInBDOOU(pSearchKey);

        List<CMMPDILdapGroup> _wgdGroups = getWGDGroupInWGDOU(pSearchKey);

        List<CMMPDILdapGroup> _inWGDButNotInBDO = (List<CMMPDILdapGroup>) CollectionUtils.subtract(_wgdGroups, _bdoGroups);
        List<CMMPDILdapGroup> _inBDOButNotInWGD = (List<CMMPDILdapGroup>) CollectionUtils.subtract(_bdoGroups, _wgdGroups);
        List<CMMPDILdapGroup> unionGroupList = new ArrayList<>(CollectionUtils.intersection(_bdoGroups, _wgdGroups));

        if (!_bdoGroups.isEmpty() || !_wgdGroups.isEmpty()) {
            logger.debug("WGD group bucket '{}': bdo={}, wgd={}, toDelete={}, toAdd={}, toUpdate={}, dryRun={}",
                    LogUtils.sanitize(pSearchKey), _bdoGroups.size(), _wgdGroups.size(),
                    _inWGDButNotInBDO.size(), _inBDOButNotInWGD.size(), unionGroupList.size(), executionDryrun);
        }

        for ( CMMPDILdapGroup wgdGroup : _inWGDButNotInBDO ){
            String _logMessage = LogUtils.sanitize(wgdGroup.getEmail()) + " could not be found in BDO OUs, removing WGD user by DN " + LogUtils.sanitize(wgdGroup.getDn());
            logger.log(Level.INFO, _logMessage);
            //this.cmmpdiLdapUserService.deleteCMMPDIUserByDN(wgdUser);
        }

        for ( CMMPDILdapGroup bdoGroup : _inBDOButNotInWGD ){
            String _logMessage = LogUtils.sanitize(bdoGroup.getEmail()) + " could not be found in WGD OUs, adding BDO user into WGD";
            logger.log(Level.INFO, _logMessage);
            this.cmmpdiLdapGroupService.createWGDCMMPDIGroup(bdoGroup);
        }

        for ( CMMPDILdapGroup bdoGroup : unionGroupList ){
            String _logMessage = LogUtils.sanitize(bdoGroup.getEmail()) + " found in both BDO and WGD OU, updating from BDO";
            logger.log(Level.INFO, _logMessage);
            this.cmmpdiLdapGroupService.updateWGDCMMPDIGroup(bdoGroup);
        }
    }


    public void syncWGDGroups() throws NamingException {
        syncWGDObjects(Constants.WgdOperation.GROUP.getCode());
    }


    public void syncWGDUsers() throws NamingException {
        syncWGDObjects(Constants.WgdOperation.USER.getCode());
    }


    private void syncWGDObjects(int mode) throws NamingException {

        int length = 2;
        char[] chars = new char[length];
        Arrays.fill(chars, 'a');

        while (true) {
            String searchKey = new String(chars);

            String _log = String.format("Handling searchKey %s", searchKey);
            logger.log(Level.TRACE, _log);

            if ( Constants.WgdOperation.USER.getCode() == mode) {
                syncWGDUserBySearchKey(searchKey);
            }
            else if ( Constants.WgdOperation.GROUP.getCode() == mode) {
                syncWGDGroupBySearchKey(searchKey);
            }

            // Increment characters from right to left (like an odometer)
            int index = length - 1;
            while (index >= 0 && chars[index] == 'z') {
                chars[index] = 'a';
                index--;
            }

            // Reached "zzz" and wrapped around to the beginning
            if (index < 0) {
                break;
            }

            chars[index]++;
        }
    }

    private void logEntering() {
        logger.log(Level.TRACE, Constants.Logging.ENTERING + LogUtils.getCurrentClassName() + "." + LogUtils.getCurrentMethodName());
    }
}
