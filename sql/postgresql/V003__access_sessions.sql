-- 账号活跃会话台账（2026-11-13）。
--
-- 背景：console「活跃会话管理」要像 Qoder 的访问日志一样，记录用户每次登录的 IP，以及登录后
-- 访问 IP 发生变化时再追加一条；同一 IP 连续访问只刷新最近活跃时间，不追加。每行是一次
-- (会话 ssn, IP) 观测，append-only。注销按 ssn 精确吊销（复用 system 的 SessionRevocation），
-- 并把该 ssn 的所有行标记 revoked=1。
--
-- 权限：app 腿按会话归属（identity.userId）校验，只能看/注销自己的会话，无权限串、不新增菜单。
-- 与 account_login_devices（每设备一行、聚合登录次数）不同：本表每 IP 变化一行，是访问流水。

CREATE TABLE IF NOT EXISTS account_access_sessions (
    id           BIGSERIAL PRIMARY KEY,
    user_id      BIGINT       NOT NULL,
    session_id   VARCHAR(64)  NOT NULL,
    client_type  VARCHAR(32)  NOT NULL DEFAULT 'unknown',
    ip           VARCHAR(64),
    region       VARCHAR(128),
    user_agent   VARCHAR(512),
    kind         VARCHAR(16)  NOT NULL,
    revoked      SMALLINT     NOT NULL DEFAULT 0,
    created_at   BIGINT       NOT NULL,
    last_seen_at BIGINT       NOT NULL
);

-- 分页：某用户的观测流水， newest first。
CREATE INDEX IF NOT EXISTS idx_account_access_sessions_user
    ON account_access_sessions (user_id, created_at DESC, id DESC);

-- 回查某会话最近一行（IP 变化判定）+ 按 ssn 批量标记吊销。
CREATE INDEX IF NOT EXISTS idx_account_access_sessions_session
    ON account_access_sessions (session_id, created_at DESC, id DESC);