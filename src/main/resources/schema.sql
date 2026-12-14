CREATE TABLE IF NOT EXISTS sessions (
    user_id TEXT NOT NULL,
    session_id TEXT NOT NULL,
    summary TEXT NOT NULL DEFAULT '',
    summary_through_message_id INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (user_id, session_id)
);

CREATE TABLE IF NOT EXISTS messages (
    message_id INTEGER PRIMARY KEY AUTOINCREMENT,
    user_id TEXT NOT NULL,
    session_id TEXT NOT NULL,
    run_id TEXT NOT NULL,
    role TEXT NOT NULL CHECK (role IN ('user', 'assistant')),
    content TEXT NOT NULL,
    FOREIGN KEY (user_id, session_id) REFERENCES sessions (user_id, session_id),
    UNIQUE (user_id, session_id, run_id, role)
);

CREATE INDEX IF NOT EXISTS idx_messages_history
    ON messages (user_id, session_id, message_id);

CREATE TABLE IF NOT EXISTS traces (
    user_id TEXT NOT NULL,
    session_id TEXT NOT NULL,
    run_id TEXT NOT NULL,
    step_number INTEGER NOT NULL,
    parse_status TEXT NOT NULL,
    error_path TEXT,
    end_reason TEXT,
    PRIMARY KEY (user_id, session_id, run_id, step_number),
    FOREIGN KEY (user_id, session_id) REFERENCES sessions (user_id, session_id)
);

CREATE TABLE IF NOT EXISTS trace_details (
    user_id TEXT NOT NULL,
    session_id TEXT NOT NULL,
    run_id TEXT NOT NULL,
    step_number INTEGER NOT NULL,
    reasoning_summary TEXT NOT NULL,
    tool_name TEXT,
    arguments_json TEXT,
    result_json TEXT,
    function_entered INTEGER,
    duration_ms INTEGER,
    PRIMARY KEY (user_id, session_id, run_id, step_number),
    FOREIGN KEY (user_id, session_id, run_id, step_number)
        REFERENCES traces (user_id, session_id, run_id, step_number)
);

CREATE TABLE IF NOT EXISTS memory_calls (
    user_id TEXT NOT NULL,
    session_id TEXT NOT NULL,
    run_id TEXT NOT NULL,
    input_code_points INTEGER NOT NULL,
    summary_code_points INTEGER NOT NULL,
    covered_through_message_id INTEGER,
    status TEXT NOT NULL CHECK (status IN ('success', 'error')),
    error_code TEXT,
    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id, session_id, run_id),
    FOREIGN KEY (user_id, session_id) REFERENCES sessions (user_id, session_id)
);

CREATE TABLE IF NOT EXISTS todos (
    todo_id INTEGER PRIMARY KEY AUTOINCREMENT,
    user_id TEXT NOT NULL,
    session_id TEXT NOT NULL,
    title TEXT NOT NULL,
    completed INTEGER NOT NULL DEFAULT 0 CHECK (completed IN (0, 1)),
    FOREIGN KEY (user_id, session_id) REFERENCES sessions (user_id, session_id)
);

CREATE INDEX IF NOT EXISTS idx_todos_session
    ON todos (user_id, session_id, todo_id);
