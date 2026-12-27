package io.github.hillmatthew2000.do_it_to_it.task;

import java.sql.Types;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** Found by Spring Data through its name and mixed into {@link TaskRepository}. */
class TaskBulkInsertsImpl implements TaskBulkInserts {

    private static final String INSERT = "insert into task"
            + " (description, status, priority, due_date, created_at, updated_at, version)"
            + " values (?, ?, ?, ?, ?, ?, 0)";

    private static final int BATCH_SIZE = 500;

    private final JdbcTemplate jdbc;

    TaskBulkInsertsImpl(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public int insertAll(List<Task> tasks) {
        jdbc.batchUpdate(INSERT, tasks, BATCH_SIZE, (statement, task) -> {
            statement.setString(1, task.getDescription());
            statement.setString(2, task.getStatus().name());
            statement.setString(3, task.getPriority().name());
            statement.setObject(4, task.getDueDate(), Types.DATE);
            // Bound the same way as Hibernate binds an Instant to a "timestamp with time zone" column.
            statement.setObject(5, task.getCreatedAt().atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE);
            statement.setObject(6, task.getUpdatedAt().atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE);
        });
        return tasks.size();
    }
}
