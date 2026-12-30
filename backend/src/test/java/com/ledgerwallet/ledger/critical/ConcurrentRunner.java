package com.ledgerwallet.ledger.critical;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Releases tasks together on several threads, and can hold them all behind one balance row. */
final class ConcurrentRunner {

  private static final Duration LIMIT = Duration.ofSeconds(60);

  private ConcurrentRunner() {}

  static <T> List<T> runTogether(int threads, List<Callable<T>> tasks) throws Exception {
    return runTogether(threads, tasks, () -> {});
  }

  /**
   * Starts the threads, releases them at once, runs {@code afterRelease} on this thread, and
   * returns every result in task order. Fails if any task threw, saying how many did.
   */
  static <T> List<T> runTogether(int threads, List<Callable<T>> tasks, Step afterRelease)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(Math.min(threads, tasks.size()));
    CountDownLatch start = new CountDownLatch(1);
    try {
      List<Future<T>> futures = new ArrayList<>();
      for (Callable<T> task : tasks) {
        futures.add(
            pool.submit(() -> {
              ready.countDown();
              if (!start.await(LIMIT.toSeconds(), TimeUnit.SECONDS)) {
                throw new AssertionError("never released");
              }
              return task.call();
            }));
      }
      if (!ready.await(LIMIT.toSeconds(), TimeUnit.SECONDS)) {
        throw new AssertionError("the threads did not all start");
      }
      start.countDown();
      afterRelease.run();
      return results(futures);
    } finally {
      stop(pool);
    }
  }

  private static void stop(ExecutorService pool) throws InterruptedException {
    pool.shutdownNow();
    if (!pool.awaitTermination(LIMIT.toSeconds(), TimeUnit.SECONDS)) {
      throw new AssertionError("threads did not stop");
    }
  }

  private static <T> List<T> results(List<Future<T>> futures) throws InterruptedException {
    long deadline = System.nanoTime() + LIMIT.toNanos();
    List<T> results = new ArrayList<>();
    Throwable first = null;
    int failed = 0;
    for (Future<T> future : futures) {
      try {
        results.add(future.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS));
      } catch (ExecutionException e) {
        failed++;
        first = first == null ? e.getCause() : first;
      } catch (TimeoutException e) {
        // Keep the failures seen so far: they usually say why the rest are slow.
        throw new AssertionError(
            "not finished after "
                + LIMIT.toSeconds()
                + "s; "
                + failed
                + " tasks had failed; first cause: "
                + rootCause(first),
            first);
      }
    }
    if (first != null) {
      throw new AssertionError(
          failed + " of " + futures.size() + " tasks failed; first cause: " + rootCause(first),
          first);
    }
    return results;
  }

  private static Throwable rootCause(Throwable failure) {
    Throwable root = failure;
    while (root != null && root.getCause() != null) {
      root = root.getCause();
    }
    return root;
  }

  interface Step {
    void run() throws Exception;
  }

  /**
   * An outside transaction holding one balance row, so that requests which need it are known to be
   * in flight together, not merely started together. {@link #close} lets them go.
   */
  static final class RowLock implements AutoCloseable {

    private final Connection holder;
    private final Connection watcher;

    RowLock(String databaseUrl, String ownerPassword, UUID account) throws SQLException {
      holder = DriverManager.getConnection(databaseUrl, "ledger_owner", ownerPassword);
      watcher = DriverManager.getConnection(databaseUrl, "ledger_owner", ownerPassword);
      holder.setAutoCommit(false);
      try (PreparedStatement lock =
          holder.prepareStatement(
              "SELECT 1 FROM account_balances WHERE account_id = ? FOR UPDATE")) {
        lock.setObject(1, account);
        lock.execute();
      }
    }

    /**
     * Waits until this many connections to the database are stuck behind a lock. The application
     * gives up on a lock after 5s, so a wait that long fails the test through the requests.
     */
    void awaitBlocked(int connections) throws SQLException, InterruptedException {
      long deadline = System.nanoTime() + Duration.ofSeconds(4).toNanos();
      int blocked = 0;
      try (Statement statement = watcher.createStatement()) {
        while (System.nanoTime() < deadline) {
          try (ResultSet row =
              statement.executeQuery(
                  "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database()"
                      + " AND cardinality(pg_blocking_pids(pid)) > 0")) {
            row.next();
            blocked = row.getInt(1);
          }
          if (blocked >= connections) {
            return;
          }
          Thread.sleep(2); // only paces the polling; the database state is what is waited for
        }
      }
      throw new AssertionError("expected " + connections + " blocked connections, saw " + blocked);
    }

    void release() throws SQLException {
      holder.rollback();
    }

    @Override
    public void close() throws SQLException {
      try (watcher) {
        holder.close(); // closing rolls back if release() was not reached
      }
    }
  }
}
