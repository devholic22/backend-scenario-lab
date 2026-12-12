DROP TABLE IF EXISTS coupon_issue;
DROP TABLE IF EXISTS coupon;

CREATE TABLE coupon (
    id             BIGSERIAL PRIMARY KEY,
    event_id       BIGINT  NOT NULL UNIQUE,
    total_quantity INT     NOT NULL,
    -- 일부러 CHECK (remaining >= 0)을 걸지 않는다.
    -- 제약이 있으면 초과 차감이 에러로 막혀 "조용히 음수가 되는" 현상을 관찰할 수 없다.
    remaining      INT     NOT NULL
);

CREATE TABLE coupon_issue (
    id        BIGSERIAL   PRIMARY KEY,
    event_id  BIGINT      NOT NULL REFERENCES coupon (event_id),
    user_id   BIGINT      NOT NULL,
    issued_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uk_coupon_issue_user_event UNIQUE (user_id, event_id)
);
