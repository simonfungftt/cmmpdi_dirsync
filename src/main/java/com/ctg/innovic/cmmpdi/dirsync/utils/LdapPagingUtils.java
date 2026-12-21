package com.ctg.innovic.cmmpdi.dirsync.utils;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.ldap.control.PagedResultsDirContextProcessor;
import org.springframework.ldap.core.ContextMapper;
import org.springframework.ldap.core.ContextSource;
import org.springframework.ldap.core.DirContextOperations;
import org.springframework.ldap.core.LdapOperations;
import org.springframework.ldap.core.LdapTemplate;
import org.springframework.ldap.core.support.SingleContextSource;
import org.springframework.ldap.odm.core.ObjectDirectoryMapper;
import org.springframework.ldap.pool2.factory.PooledContextSource;
import org.springframework.ldap.query.LdapQuery;

import javax.naming.directory.SearchControls;
import java.util.ArrayList;
import java.util.List;

/**
 * Utility for executing paged LDAP searches so queries exceeding server size limits
 * (e.g. Active Directory's default 1000-entry MaxPageSize) return all matching entries.
 */
public final class LdapPagingUtils {

    private static final Logger logger = LogManager.getLogger(LdapPagingUtils.class);

    public static final int DEFAULT_PAGE_SIZE = 1000;
    public static final long DEFAULT_PAGE_DELAY_MS = 1000L;

    private LdapPagingUtils() {
        throw new UnsupportedOperationException("Utility class cannot be instantiated");
    }

    public static <T> List<T> findAllPaged(LdapTemplate ldapTemplate, LdapQuery query, Class<T> clazz) {
        return findAllPaged(ldapTemplate, query, clazz, DEFAULT_PAGE_SIZE, DEFAULT_PAGE_DELAY_MS);
    }

    public static <T> List<T> findAllPaged(
            LdapTemplate ldapTemplate, LdapQuery query, Class<T> clazz, int pageSize) {
        return findAllPaged(ldapTemplate, query, clazz, pageSize, DEFAULT_PAGE_DELAY_MS);
    }

    /**
     * Executes a paged LDAP search and maps each result using Spring LDAP's {@link ObjectDirectoryMapper},
     * optionally sleeping {@code pageDelayMs} milliseconds between consecutive pages to throttle load
     * on the directory server.
     *
     * <p>All pages are fetched on a single LDAP connection via
     * {@link SingleContextSource#doWithSingleContext} because LDAP servers (including Active Directory)
     * bind the paging cookie to the connection that initiated the search. When the template uses a
     * {@link PooledContextSource}, its underlying unpooled {@link ContextSource} is unwrapped because
     * pooled {@code DelegatingLdapContext} wrappers forbid {@code setRequestControls}.
     */
    public static <T> List<T> findAllPaged(
            LdapTemplate ldapTemplate, LdapQuery query, Class<T> clazz, int pageSize, long pageDelayMs) {
        ObjectDirectoryMapper odm = ldapTemplate.getObjectDirectoryMapper();
        return findAllPaged(
                ldapTemplate,
                query,
                (ContextMapper<T>) ctx -> odm.mapFromLdapDataEntry((DirContextOperations) ctx, clazz),
                clazz.getSimpleName(),
                pageSize,
                pageDelayMs
        );
    }

    /**
     * Executes a paged LDAP search using a custom {@link ContextMapper}, enabling lightweight
     * attribute-projected queries (via {@code query.attributes(...)}) without full ODM deserialization.
     */
    public static <T> List<T> findAllPaged(
            LdapTemplate ldapTemplate,
            LdapQuery query,
            ContextMapper<T> mapper,
            String resultLabel,
            int pageSize,
            long pageDelayMs) {

        int effectivePageSize = pageSize > 0 ? pageSize : DEFAULT_PAGE_SIZE;
        long effectiveDelayMs = Math.max(0L, pageDelayMs);
        long startMs = System.currentTimeMillis();

        String filter = query.filter().encode();
        SearchControls searchControls = new SearchControls();
        searchControls.setSearchScope(
                query.searchScope() != null ? query.searchScope().getId() : SearchControls.SUBTREE_SCOPE);
        if (query.attributes() != null) {
            searchControls.setReturningAttributes(query.attributes());
        }

        // Unwrap PooledContextSource so SingleContextSource obtains a raw LdapContext
        // that allows setRequestControls() for RFC 2696 paged search cookies.
        ContextSource targetContextSource = ldapTemplate.getContextSource();
        if (targetContextSource instanceof PooledContextSource pooled) {
            targetContextSource = pooled.getContextSource();
        }

        logger.debug("Starting paged LDAP search: base='{}', type={}, pageSize={}, pageDelayMs={}",
                LogUtils.sanitize(query.base()), resultLabel, effectivePageSize, effectiveDelayMs);

        List<T> results = new ArrayList<>();
        int[] pageCounter = {0};

        // Keep all pages on one dedicated LDAP connection because AD binds the paging cookie to the connection.
        SingleContextSource.doWithSingleContext(
                targetContextSource,
                (LdapOperations operations) -> {
                    PagedResultsDirContextProcessor processor =
                            new PagedResultsDirContextProcessor(effectivePageSize);
                    while (true) {
                        pageCounter[0]++;
                        long pageStartMs = System.currentTimeMillis();

                        // Fetch one page and map each DirContextOperations entry with the supplied mapper
                        List<T> page = operations.search(
                                query.base(),
                                filter,
                                searchControls,
                                mapper,
                                processor
                        );
                        for (T item : page) {
                            if (item != null) {
                                results.add(item);
                            }
                        }

                        // Check hasMore and non-empty cookie on the COMPLETED processor BEFORE constructing the next one
                        // (the PagedResultsDirContextProcessor constructor always resets more=true).
                        byte[] nextCookieBytes = processor.getCookie() != null
                                ? processor.getCookie().getCookie()
                                : null;
                        boolean hasMore = processor.hasMore()
                                && nextCookieBytes != null
                                && nextCookieBytes.length > 0;

                        logger.debug("Paged LDAP search page {} fetched {} entries (runningTotal={}, hasMore={}, pageElapsedMs={}) from base='{}'",
                                pageCounter[0], page.size(), results.size(), hasMore,
                                System.currentTimeMillis() - pageStartMs, LogUtils.sanitize(query.base()));

                        if (!hasMore) {
                            break;
                        }

                        // Advance using the server-returned cookie for the next page
                        processor = new PagedResultsDirContextProcessor(
                                effectivePageSize, processor.getCookie());

                        // Throttle between pages only when more pages remain (never sleep after the final page)
                        if (effectiveDelayMs > 0L) {
                            logger.debug("Sleeping {} ms before fetching page {} from base='{}'",
                                    effectiveDelayMs, pageCounter[0] + 1, LogUtils.sanitize(query.base()));
                            try {
                                Thread.sleep(effectiveDelayMs);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                logger.warn("Interrupted while sleeping between LDAP pages for base='{}'",
                                        LogUtils.sanitize(query.base()));
                                break;
                            }
                        }
                    }
                    return null;
                },
                true,
                false,
                true
        );

        logger.debug("Completed paged LDAP search: base='{}', type={}, pages={}, totalEntries={}, elapsedMs={}",
                LogUtils.sanitize(query.base()), resultLabel, pageCounter[0],
                results.size(), System.currentTimeMillis() - startMs);

        return results;
    }
}
