ALTER TABLE projects
    ADD COLUMN daily_download_bytes bigint NOT NULL DEFAULT 1073741824 CHECK (daily_download_bytes > 0),
    ADD COLUMN monthly_download_bytes bigint NOT NULL DEFAULT 10737418240 CHECK (monthly_download_bytes > 0);

CREATE TABLE download_days (
    project_id uuid NOT NULL REFERENCES projects(id),
    day date NOT NULL,
    admitted_bytes bigint NOT NULL DEFAULT 0 CHECK (admitted_bytes >= 0),
    PRIMARY KEY (project_id, day)
);
CREATE INDEX download_days_day_idx ON download_days(day);

-- Historical transfers have no timestamps. Conservatively charge the lifetime
-- observed counter to the migration day rather than reset existing use to zero.
INSERT INTO download_days(project_id,day,admitted_bytes)
SELECT id,(now() AT TIME ZONE 'UTC')::date,downloaded_bytes FROM projects WHERE downloaded_bytes > 0;
