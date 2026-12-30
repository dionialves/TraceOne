package br.com.scriptping.aggregation;

import java.sql.SQLException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.TransactionTimedOutException;

public final class BatchTimeout {
    private BatchTimeout() {}

    public static boolean matches(Throwable failure) {
        for (Throwable cause=failure; cause!=null; cause=cause.getCause()) {
            if (cause instanceof QueryTimeoutException || cause instanceof TransactionTimedOutException) return true;
            if (cause instanceof org.hibernate.TransactionException
                && "transaction timeout expired".equalsIgnoreCase(cause.getMessage())) return true;
            if (cause instanceof SQLException sql && ("57014".equals(sql.getSQLState())
                || "55P03".equals(sql.getSQLState()) || "25P04".equals(sql.getSQLState()))) return true;
        }
        return false;
    }

    public static int reduce(int size) { return Math.min(size,Math.max(100,size/2)); }
}
