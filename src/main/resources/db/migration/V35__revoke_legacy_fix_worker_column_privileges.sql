-- Table ACLs do not enumerate logins granted access only to individual columns.
DO $$
DECLARE
    legacy record;
BEGIN
    FOR legacy IN
        SELECT DISTINCT c.relname, col.attname,
            CASE WHEN a.grantee = 0 THEN 'PUBLIC' ELSE quote_ident(r.rolname) END AS grantee
        FROM pg_catalog.pg_class c
        JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
        JOIN pg_catalog.pg_attribute col ON col.attrelid = c.oid
        CROSS JOIN LATERAL pg_catalog.aclexplode(col.attacl) a
        LEFT JOIN pg_catalog.pg_roles r ON r.oid = a.grantee
        WHERE n.nspname = '${flyway:defaultSchema}'
            AND c.relname IN ('fix_worker_operators', 'fix_worker_attempts')
            AND col.attnum > 0 AND NOT col.attisdropped
            AND a.grantee <> c.relowner
    LOOP
        EXECUTE format('REVOKE ALL PRIVILEGES (%I) ON TABLE %I.%I FROM %s CASCADE',
            legacy.attname, '${flyway:defaultSchema}', legacy.relname, legacy.grantee);
    END LOOP;
END;
$$;
