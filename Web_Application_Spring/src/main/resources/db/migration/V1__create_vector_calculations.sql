CREATE TABLE IF NOT EXISTS vector_calculations (
    id             BIGSERIAL PRIMARY KEY,
    owner_subject  VARCHAR(128)     NOT NULL,
    x              DOUBLE PRECISION NOT NULL,
    y              DOUBLE PRECISION NOT NULL,
    z              DOUBLE PRECISION NOT NULL,
    magnitude      DOUBLE PRECISION NOT NULL,
    calculated_at  TIMESTAMPTZ      NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_vector_calc_owner_time
    ON vector_calculations (owner_subject, calculated_at DESC, id DESC);