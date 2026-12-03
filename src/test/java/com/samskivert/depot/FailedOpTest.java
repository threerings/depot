//
// Depot library - a Java relational persistence library
// https://github.com/threerings/depot/blob/master/LICENSE

package com.samskivert.depot;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.Test;
import static org.junit.Assert.*;

import com.samskivert.depot.impl.Modifier;
import com.samskivert.depot.impl.jdbc.DatabaseLiaison;

/**
 * Tests that an operation that fails on a connection with auto-commit off does not leave its locks
 * held: a server keeps that connection open, and until its next commit every other connection
 * that touches the same rows waits.
 */
public class FailedOpTest extends TestBase
{
    @Test public void testDuplicateKeyReleasesItsLocks ()
        throws Exception
    {
        TestRepository server = createRepository("dupkey");
        TestRecord rec = createTestRecord(1);
        server.insert(rec);
        try {
            server.insert(createTestRecord(1));
            fail("Inserting a duplicate key should have failed");
        } catch (DuplicateKeyException dke) {
            // expected
        }

        // another server on the same database deletes the row the failed insert collided with
        TestRepository other = createRepository("dupkey");
        assertTrue("The failed insert's locks blocked another connection",
                   finishesInTime(() -> other.delete(TestRecord.getKey(rec.recordId))));

        // the first server's connection still works
        assertNull(server.loadNoCache(rec.recordId));
    }

    @Test public void testFailedOpWaitsForAnotherThreadsOpOnTheSharedConnection ()
        throws Exception
    {
        StaticConnectionProvider conprov = createProvider("sharedconn");
        Connection raw = conprov.getConnection("sharedconn", false);
        raw.createStatement().executeUpdate("create table WRITES (ID int primary key)");
        raw.commit();
        TestRepository repo = createRepository("sharedconn", conprov);
        TestRecord rec = createTestRecord(1);
        repo.insert(rec);

        // one thread writes and is still mid-op, its write not yet committed...
        CountDownLatch written = new CountDownLatch(1), finish = new CountDownLatch(1);
        Thread writer = new Thread(() -> repo.ctx().invoke(new Modifier() {
            @Override protected int invoke (Connection conn, DatabaseLiaison liaison)
                throws SQLException {
                int mods = conn.createStatement().executeUpdate("insert into WRITES values (1)");
                written.countDown();
                await(finish);
                return mods;
            }
        }), "writer");
        writer.start();
        await(written);

        // ...when another thread's op fails on the same connection and is rolled back
        Thread failer = new Thread(() -> {
            try {
                repo.insert(createTestRecord(1));
            } catch (DuplicateKeyException dke) {
                // expected
            }
        }, "failer");
        failer.start();
        failer.join(FAILER_HEAD_START_MILLIS);
        finish.countDown();
        writer.join();
        failer.join();

        ResultSet rs = raw.createStatement().executeQuery("select count(*) from WRITES");
        rs.next();
        assertEquals("The failed op rolled back the other thread's write", 1, rs.getInt(1));
        repo.delete(TestRecord.getKey(rec.recordId));
    }

    protected static void await (CountDownLatch latch)
    {
        try {
            assertTrue(latch.await(LOCK_WAIT_SECONDS, TimeUnit.SECONDS));
        } catch (InterruptedException ie) {
            throw new RuntimeException(ie);
        }
    }

    /**
     * Runs the given action on a daemon thread, which a lock that is never released leaves blocked
     * without holding up the test run.
     */
    protected static boolean finishesInTime (Runnable action)
        throws InterruptedException, ExecutionException
    {
        FutureTask<Void> task = new FutureTask<>(action, null);
        Thread thread = new Thread(task, "FailedOpTest");
        thread.setDaemon(true);
        thread.start();
        try {
            task.get(LOCK_WAIT_SECONDS, TimeUnit.SECONDS);
            return true;
        } catch (TimeoutException te) {
            return false;
        }
    }

    /**
     * Creates a repository with its own connection.
     */
    protected static TestRepository createRepository (String dbname)
    {
        return createRepository(dbname, createProvider(dbname));
    }

    protected static TestRepository createRepository (String dbname, ConnectionProvider conprov)
    {
        PersistenceContext ctx = new PersistenceContext();
        ctx.init(dbname, conprov, new TestCacheAdapter());
        return new TestRepository(ctx);
    }

    /**
     * Creates a provider that keeps one connection to the database, with auto-commit off, as a
     * server that shares a connection among its threads runs it.
     */
    protected static StaticConnectionProvider createProvider (String dbname)
    {
        Properties props = new Properties();
        props.put("default.driver", "org.hsqldb.jdbcDriver");
        props.put("default.url", "jdbc:hsqldb:mem:" + dbname);
        props.put("default.username", "sa");
        props.put("default.password", "");
        props.put("default.autocommit", "false");
        return new StaticConnectionProvider(props);
    }

    /** How long the failing thread may run while the other thread's op is in progress; a failing
     * op that doesn't wait for the connection rolls back well within it. */
    protected static final long FAILER_HEAD_START_MILLIS = 500;

    /** How long the other connection may take to get its lock before the test gives up. */
    protected static final int LOCK_WAIT_SECONDS = 5;
}
