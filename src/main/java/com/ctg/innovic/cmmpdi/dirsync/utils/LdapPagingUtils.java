package com.ctg.innovic.cmmpdi.dirsync.utils;

import org.springframework.ldap.control.PagedResultsDirContextProcessor;
import org.springframework.ldap.core.ContextMapper;
import org.springframework.ldap.core.DirContextOperations;
import org.springframework.ldap.core.LdapOperations;
import org.springframework.ldap.core.LdapTemplate;
import org.springframework.ldap.core.support.SingleContextSource;
import org.springframework.ldap.odm.core.ObjectDirectoryMapper;
import org.springframework.ldap.query.LdapQuery;

import javax.naming.directory.SearchControls;
import java.util.ArrayList;
import java.util.List;

/**
 * Utility for executing paged LDAP searches so queries exceeding server size limits
 * (e.g. Active Directory's default 1000-entry MaxPageSize) return all matching entries.
 */
public final class LdapPagingUtils {

    public static final int DEFAULT_PAGE_SIZE = 500;

    private LdapPagingUtils() {
        throw new UnsupportedOperationException("Utility class cannot be instantiated");
    }

    public static <T> List<T> findAllPaged(LdapTemplate ldapTemplate, LdapQuery query, Class<T> clazz) {
        return findAllPaged(ldapTemplate, query, clazz, DEFAULT_PAGE_SIZE);
    }

    /**
     * Executes a paged LDAP search and maps each result using Spring LDAP's {@link ObjectDirectoryMapper}.
     *
     * <p>All pages are fetched on a single borrowed LDAP connection via
     * {@link SingleContextSource#doWithSingleContext} because LDAP servers (including Active Directory)
     * bind the paging cookie to the connection that initiated the search.
     */
    public static <T> List<T> findAllPaged(
            LdapTemplate ldapTemplate, LdapQuery query, Class<T> clazz, int pageSize) {

        int effectivePageSize = pageSize > 0 ? pageSize : DEFAULT_PAGE_SIZE;
        ObjectDirectoryMapper odm = ldapTemplate.getObjectDirectoryMapper();
        String filter = query.filter().encode();
        SearchControls searchControls = new SearchControls();
        searchControls.setSearchScope(
                query.searchScope() != null ? query.searchScope().getId() : SearchControls.SUBTREE_SCOPE);
        if (query.attributes() != null) {
            searchControls.setReturningAttributes(query.attributes());
        }

        List<T> results = new ArrayList<>();
        SingleContextSource.doWithSingleContext(
                ldapTemplate.getContextSource(),
                (LdapOperations operations) -> {
                    PagedResultsDirContextProcessor processor =
                            new PagedResultsDirContextProcessor(effectivePageSize);
                    do {
                        // Fetch one page and map each DirContextOperations entry to the ODM DTO class
                        List<T> page = operations.search(
                                query.base(),
                                filter,
                                searchControls,
                                (ContextMapper<T>) ctx -> odm.mapFromLdapDataEntry((DirContextOperations) ctx, clazz),
                                processor
                        );
                        results.addAll(page);
                        // Advance using the server-returned cookie until no more pages remain
                        processor = new PagedResultsDirContextProcessor(
                                effectivePageSize, processor.getCookie());
                    } while (processor.hasMore());
                    return null;
                },
                false,
                false,
                true
        );

        return results;
    }
}
