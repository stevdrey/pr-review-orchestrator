-- V33 attempts have no authenticated login attribution. They remain visible to administrators,
-- but only recovery can release an outstanding legacy attempt.
ALTER TABLE fix_worker_attempts ADD COLUMN operator_role name;

-- Revoke every prior direct grant: RLS does not cover TRUNCATE. RLS remains a second layer.
-- Keep the functions owned by the table owner.
ALTER TABLE fix_worker_operators ENABLE ROW LEVEL SECURITY;
ALTER TABLE fix_worker_attempts ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON fix_worker_operators, fix_worker_attempts FROM PUBLIC;
DO $$
DECLARE
    legacy record;
BEGIN
    FOR legacy IN
        SELECT DISTINCT c.relname, r.rolname
        FROM pg_catalog.pg_class c
        JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
        CROSS JOIN LATERAL pg_catalog.aclexplode(c.relacl) a
        JOIN pg_catalog.pg_roles r ON r.oid = a.grantee
        WHERE n.nspname = '${flyway:defaultSchema}'
            AND c.relname IN ('fix_worker_operators', 'fix_worker_attempts')
            AND a.grantee <> c.relowner
    LOOP
        EXECUTE format('REVOKE ALL ON %I.%I FROM %I CASCADE', '${flyway:defaultSchema}', legacy.relname, legacy.rolname);
    END LOOP;
END;
$$;

CREATE FUNCTION fix_worker_operator_allowed(p_installation bigint, p_repository bigint, p_operator bigint)
RETURNS boolean LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT EXISTS (
        SELECT 1 FROM "${flyway:defaultSchema}".fix_worker_operators o
        JOIN "${flyway:defaultSchema}".installation_repositories r USING (installation_id, repository_id)
        JOIN "${flyway:defaultSchema}".installations i USING (installation_id)
        WHERE (o.installation_id, o.repository_id, o.database_role, o.operator_id) =
            (p_installation, p_repository, session_user, p_operator)
            AND i.status = 'ACTIVE' AND r.enabled
        FOR SHARE OF i, r, o
    );
$$;
REVOKE ALL ON FUNCTION fix_worker_operator_allowed(bigint, bigint, bigint) FROM PUBLIC;

-- Called only inside the reservation and settlement functions under the migration owner's privileges.
CREATE FUNCTION fix_worker_target_current(
    p_installation bigint, p_repository bigint, p_pr integer, p_head text, p_operator bigint
) RETURNS boolean LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF NOT "${flyway:defaultSchema}".fix_worker_operator_allowed(p_installation, p_repository, p_operator) THEN
        RETURN false;
    END IF;
    PERFORM pg_advisory_xact_lock_shared(hashtextextended(
        'review-policy:' || p_installation || ':' || p_repository, 0));
    IF coalesce((
        SELECT v.held FROM "${flyway:defaultSchema}".repository_review_policy_versions v
        WHERE (v.installation_id, v.repository_id) = (p_installation, p_repository)
        ORDER BY v.version DESC LIMIT 1
    ), false) THEN
        RETURN false;
    END IF;
    RETURN EXISTS (
        SELECT 1 FROM "${flyway:defaultSchema}".pr_review_states p
        WHERE (p.installation_id, p.repository_id, p.pr_number) = (p_installation, p_repository, p_pr)
            AND p.head_sha = p_head AND p.state <> 'PAUSED'
        FOR SHARE OF p
    );
END;
$$;
REVOKE ALL ON FUNCTION fix_worker_target_current(bigint, bigint, integer, text, bigint) FROM PUBLIC;

CREATE FUNCTION reserve_fix_worker_attempt(
    p_attempt uuid, p_installation bigint, p_repository bigint, p_pr integer, p_head text, p_operator bigint,
    p_archive text, p_image text
) RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF NOT "${flyway:defaultSchema}".fix_worker_target_current(p_installation, p_repository, p_pr, p_head, p_operator)
    THEN
        RETURN false;
    END IF;
    INSERT INTO "${flyway:defaultSchema}".fix_worker_attempts (
        attempt_id, installation_id, repository_id, pr_number, head_sha, operator_id, operator_role,
        archive_sha256, image_id
    ) VALUES (p_attempt, p_installation, p_repository, p_pr, p_head, p_operator, session_user, p_archive, p_image)
    ON CONFLICT DO NOTHING;
    RETURN FOUND;
END;
$$;
REVOKE ALL ON FUNCTION reserve_fix_worker_attempt(uuid, bigint, bigint, integer, text, bigint, text, text)
    FROM PUBLIC;

CREATE FUNCTION finish_fix_worker_attempt(
    p_attempt uuid, p_installation bigint, p_repository bigint, p_pr integer, p_head text, p_operator bigint,
    p_status text, p_patch text
) RETURNS text LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    outcome text := p_status;
BEGIN
    IF p_status IS NULL OR p_status NOT IN ('DISABLED', 'NO_PATCH', 'PROPOSED', 'TIMED_OUT',
        'OUTPUT_LIMIT', 'WORKER_FAILED', 'CLEANUP_REQUIRED')
        OR (p_status = 'PROPOSED') <> (p_patch IS NOT NULL) THEN
        RAISE EXCEPTION 'Invalid fix worker settlement' USING ERRCODE = '23514';
    END IF;

    IF p_status = 'PROPOSED' AND
        NOT "${flyway:defaultSchema}".fix_worker_target_current(p_installation, p_repository, p_pr, p_head, p_operator)
    THEN
        outcome := 'STALE';
    END IF;

    -- An owner can report cleanup after revocation. Only a currently eligible proposal carries a patch hash.
    UPDATE "${flyway:defaultSchema}".fix_worker_attempts
        SET status = outcome, patch_sha256 = CASE WHEN outcome = 'PROPOSED' THEN p_patch END,
            finished_at = clock_timestamp()
        WHERE attempt_id = p_attempt AND status = 'RUNNING' AND
            (installation_id, repository_id, pr_number, head_sha, operator_id, operator_role) =
            (p_installation, p_repository, p_pr, p_head, p_operator, session_user);
    IF FOUND THEN
        RETURN outcome;
    END IF;
    RETURN NULL;
END;
$$;
REVOKE ALL ON FUNCTION finish_fix_worker_attempt(uuid, bigint, bigint, integer, text, bigint, text, text)
    FROM PUBLIC;

-- Grant only to a recovery administrator who has verified cleanup on the worker host.
CREATE FUNCTION recover_fix_worker_attempt(p_attempt uuid)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    UPDATE "${flyway:defaultSchema}".fix_worker_attempts SET status = 'RECOVERED', finished_at = clock_timestamp()
        WHERE attempt_id = p_attempt AND status IN ('RUNNING', 'CLEANUP_REQUIRED');
    RETURN FOUND;
END;
$$;
REVOKE ALL ON FUNCTION recover_fix_worker_attempt(uuid) FROM PUBLIC;
