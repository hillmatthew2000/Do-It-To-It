package io.github.hillmatthew2000.do_it_to_it.task;

import java.util.List;

/** Adds many new tasks at once; part of {@link TaskRepository}. */
interface TaskBulkInserts {

    /**
     * Inserts new, never-saved tasks in one JDBC batch, in list order, each at version 0. This is
     * much faster than persisting them one by one: identity ids stop Hibernate from batching inserts,
     * and every persisted entity would also be tracked and dirty-checked until the transaction ends.
     * The tasks passed in are not updated with their ids.
     *
     * @return how many tasks were inserted
     */
    int insertAll(List<Task> tasks);
}
