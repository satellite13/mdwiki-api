package com.mdwiki.model

/**
 * `QUEUED → RUNNING → SUCCEEDED | FAILED | CANCELLED`. Отмена кооперативная:
 * для RUNNING ставится `jobs.cancel_requested`, обработчик проверяет его в цикле.
 */
enum class JobStatus {
    QUEUED, RUNNING, SUCCEEDED, FAILED, CANCELLED;

    val isTerminal: Boolean get() = this == SUCCEEDED || this == FAILED || this == CANCELLED
}
