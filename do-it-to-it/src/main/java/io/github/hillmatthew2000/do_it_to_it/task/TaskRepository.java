package io.github.hillmatthew2000.do_it_to_it.task;

import java.time.LocalDate;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Persistence for {@link Task}s. */
public interface TaskRepository extends JpaRepository<Task, Long>, TaskBulkInserts {

    /**
     * Finds tasks matching the optional filters.
     *
     * @param status only tasks with this status, or {@code null} for any status
     * @param descriptionPattern a lower-case SQL {@code LIKE} pattern escaped with {@code \}, or
     *     {@code null} to match every description
     */
    @Query("""
            select t from Task t
            where (:status is null or t.status = :status)
              and (:pattern is null or lower(t.description) like :pattern escape '\\')
            """)
    List<Task> search(@Param("status") TaskStatus status, @Param("pattern") String descriptionPattern);

    /**
     * Counts tasks by state in one pass over the table.
     *
     * @param today tasks that are not completed and were due before this date count as overdue
     */
    @Query("""
            select new io.github.hillmatthew2000.do_it_to_it.task.TaskStats(
                count(t),
                coalesce(sum(case when t.status = PENDING then 1 else 0 end), 0L),
                coalesce(sum(case when t.status = IN_PROGRESS then 1 else 0 end), 0L),
                coalesce(sum(case when t.status = COMPLETED then 1 else 0 end), 0L),
                coalesce(sum(case when t.dueDate < :today and t.status <> COMPLETED then 1 else 0 end), 0L))
            from Task t
            """)
    TaskStats stats(@Param("today") LocalDate today);

    /**
     * Deletes every task with the given status in a single statement, without loading the tasks first.
     *
     * @return how many tasks were deleted
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("delete from Task t where t.status = :status")
    int deleteAllWithStatus(@Param("status") TaskStatus status);
}
