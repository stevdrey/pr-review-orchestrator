-- Run as the audit administrator. The result is a history, including resolved holds.
SELECT a.installation_id, a.repository_id, a.pr_number, a.head_sha, a.attempt_id,
       a.operator_id, a.operator_role, a.repair_observation_id, a.repair_workflow_id,
       a.repair_fingerprint, a.repair_scope_sha256, a.archive_sha256, a.image_id, a.repair_verifier_image_id,
       a.status, a.started_at, a.finished_at, a.patch_sha256,
       CASE a.status
           WHEN 'RUNNING' THEN 'CHECK_WORKER'
           WHEN 'CLEANUP_REQUIRED' THEN 'VERIFY_CLEANUP'
           WHEN 'CI_NO_PROGRESS' THEN 'REVIEW_PAUSE'
           WHEN 'PROPOSED' THEN 'REVIEW_PATCH'
           ELSE 'INVESTIGATE'
       END AS human_action,
       t.transition_id AS pause_id
FROM fix_worker_attempts a
LEFT JOIN pr_review_transitions t
    ON (t.installation_id, t.repository_id, t.pr_number, t.transition_id, t.resulting_head_sha)
     = (a.installation_id, a.repository_id, a.pr_number, a.attempt_id, a.head_sha)
   AND t.action = 'STOP_NO_PROGRESS' AND t.resulting_state = 'PAUSED'
WHERE a.repair_observation_id IS NOT NULL
ORDER BY a.started_at DESC, a.attempt_id;
