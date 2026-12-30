package com.ledgerwallet.ledger.support;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * A DataSource that tells the test about every statement just before it runs, and about COMMIT. The
 * test can count them, pause on one, or throw to simulate a failure at exactly that step. This is
 * how failures are injected without any hook in production code.
 */
public final class InterceptedDataSource extends DelegatingDataSource {

  public interface Hook {
    void before(String sql) throws Exception;
  }

  private final Hook hook;

  public InterceptedDataSource(DataSource target, Hook hook) {
    super(target);
    this.hook = hook;
  }

  @Override
  public Connection getConnection() throws SQLException {
    Connection real = super.getConnection();
    return proxy(
        Connection.class,
        (proxy, method, args) -> {
          if (method.getName().equals("commit")) {
            try {
              hook.before("COMMIT");
            } catch (SQLException e) {
              // As with a real failed commit, the server has thrown the transaction away.
              real.rollback();
              throw e;
            }
          }
          Object result = call(real, method, args);
          if (method.getName().equals("prepareStatement")) {
            return intercept((PreparedStatement) result, (String) args[0]);
          }
          return result;
        });
  }

  private PreparedStatement intercept(PreparedStatement real, String sql) {
    return proxy(
        PreparedStatement.class,
        (proxy, method, args) -> {
          if (method.getName().startsWith("execute")) {
            hook.before(sql.strip());
          }
          return call(real, method, args);
        });
  }

  private static <T> T proxy(Class<T> type, InvocationHandler handler) {
    return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
  }

  private static Object call(Object target, Method method, Object[] args) throws Throwable {
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException e) {
      throw e.getCause();
    }
  }
}
