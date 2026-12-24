ALTER TABLE patch_review
    ADD COLUMN publication_mode varchar(9) NOT NULL DEFAULT 'SIMULATED',
    ADD COLUMN publication_repository text;

-- Preserve already recorded external outcomes. Legacy pending approvals stay in simulation.
UPDATE patch_review
SET publication_mode = 'GITHUB',
    publication_repository = substring(pr_url FROM '^https://github[.]com/([^/]+/[^/]+)/pull/[0-9]+$')
WHERE pr_url ~ '^https://github[.]com/[^/]+/[^/]+/pull/[0-9]+$';

ALTER TABLE patch_review ADD CONSTRAINT patch_review_publication_destination CHECK (
    (publication_mode = 'SIMULATED' AND publication_repository IS NULL)
    OR (publication_mode = 'GITHUB' AND publication_repository IS NOT NULL AND decision = 'APPROVE')
);
