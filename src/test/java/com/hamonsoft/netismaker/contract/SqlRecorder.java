package com.hamonsoft.netismaker.contract;

import javax.sql.DataSource;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 실제 JdbcTemplate에 꽂는 SQL 기록용 가짜 DataSource(JDK 프록시). DB 없이 Java 사용량 클래스가 실행하는 SQL 글을 그대로 뽑는다.
 * Connection.prepareStatement의 모든 오버로드(와 Statement.executeQuery/executeUpdate/execute(String))가 SQL을 순서대로 기록하고, PreparedStatement는 값 설정을 무시하며
 * executeQuery는 빈 ResultSet(next()=false), executeUpdate는 0을 돌려주고 나머지는 기본값(0·false·null)이다.
 */
final class SqlRecorder {

    private final List<String> recorded = new ArrayList<>();
    private final ResultSet emptyResult = (ResultSet) proxy(ResultSet.class, (self, method, args) -> defaultFor(method.getReturnType()));
    private final PreparedStatement statement = (PreparedStatement) proxy(PreparedStatement.class, (self, method, args) -> {
        return switch (method.getName()) {
            case "executeQuery" -> emptyResult;
            case "executeUpdate" -> 0;
            default -> defaultFor(method.getReturnType());
        };
    });
    /** JdbcTemplate.query(String, RowMapper)는 PreparedStatement가 아니라 Statement로 SQL을 실행한다(수집기·최초 시각 조회가 그 경우). */
    private final Statement plainStatement = (Statement) proxy(Statement.class, (self, method, args) -> {
        String name = method.getName();
        if (args != null && args.length > 0 && args[0] instanceof String sql
                && (name.equals("executeQuery") || name.equals("executeUpdate") || name.equals("execute"))) {
            recorded.add(sql);
        }
        return switch (name) {
            case "executeQuery" -> emptyResult;
            case "executeUpdate" -> 0;
            default -> defaultFor(method.getReturnType());
        };
    });
    private final Connection connection = (Connection) proxy(Connection.class, (self, method, args) -> {
        if (method.getName().equals("prepareStatement")) {
            recorded.add((String) args[0]);
            return statement;
        }
        if (method.getName().equals("createStatement")) {
            return plainStatement;
        }
        return defaultFor(method.getReturnType());
    });
    private final DataSource dataSource = (DataSource) proxy(DataSource.class, (self, method, args) -> {
        if (method.getName().equals("getConnection")) {
            return connection;
        }
        return defaultFor(method.getReturnType());
    });

    DataSource dataSource() {
        return dataSource;
    }

    /** 지금까지 기록한 SQL을 돌려주고 비운다. */
    List<String> take() {
        List<String> out = List.copyOf(recorded);
        recorded.clear();
        return out;
    }

    private static Object proxy(Class<?> type, InvocationHandler handler) {
        return Proxy.newProxyInstance(SqlRecorder.class.getClassLoader(), new Class<?>[]{type}, (self, method, args) -> {
            if (method.getDeclaringClass() == Object.class) {
                return switch (method.getName()) {
                    case "toString" -> type.getSimpleName() + "(SqlRecorder)";
                    case "hashCode" -> System.identityHashCode(self);
                    case "equals" -> self == args[0];
                    default -> null;
                };
            }
            return handler.invoke(self, method, args);
        });
    }

    private static Object defaultFor(Class<?> type) {
        if (!type.isPrimitive() || type == void.class) {
            return null;
        }
        if (type == boolean.class) return false;
        if (type == long.class) return 0L;
        if (type == int.class) return 0;
        if (type == short.class) return (short) 0;
        if (type == byte.class) return (byte) 0;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        return (char) 0;
    }
}
