/*
 * JBoss, Home of Professional Open Source.
 * Copyright 2017 Red Hat, Inc., and individual contributors
 * as indicated by the @author tags.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.wildfly.httpclient.transaction;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.net.URI;
import java.util.Hashtable;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import javax.naming.Context;
import javax.naming.InitialContext;
import javax.naming.NamingException;
import jakarta.transaction.HeuristicMixedException;
import jakarta.transaction.HeuristicRollbackException;
import jakarta.transaction.InvalidTransactionException;
import jakarta.transaction.NotSupportedException;
import jakarta.transaction.RollbackException;
import jakarta.transaction.Synchronization;
import jakarta.transaction.SystemException;
import jakarta.transaction.Transaction;
import jakarta.transaction.TransactionManager;
import javax.transaction.xa.XAException;
import javax.transaction.xa.XAResource;
import javax.transaction.xa.Xid;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.wildfly.common.annotation.NotNull;
import org.wildfly.httpclient.common.HTTPTestServer;
import org.wildfly.httpclient.common.HttpStickinessHelper;
import org.wildfly.httpclient.common.HttpTargetContext;
import org.wildfly.httpclient.common.WildflyHttpContext;
import org.wildfly.transaction.client.ImportResult;
import org.wildfly.transaction.client.LocalTransactionContext;
import org.wildfly.transaction.client.RemoteUserTransaction;
import org.wildfly.transaction.client.SimpleXid;
import org.wildfly.transaction.client.XAImporter;
import org.wildfly.transaction.client.spi.LocalTransactionProvider;
import org.wildfly.transaction.client.spi.SubordinateTransactionControl;
import io.undertow.server.handlers.CookieImpl;

/**
 * TODO: this test needs a lot of work. It does not really test much at the moment.
 *
 * @author Stuart Douglas
 */
@RunWith(HTTPTestServer.class)
public class SimpleTransactionOperationsTestCase {

    private static final String RECOVERY_PARENT = "coordinator-0";
    private static final Xid RECOVERED_XID = new SimpleXid(0x4a42, new byte[] {1, 2, 3}, new byte[] {4});

    private static final String NODE_NAME_PROPERTY = "jboss.node.name";

    static final AtomicInteger commits = new AtomicInteger();
    static volatile Xid lastXid;
    static final Map<Xid, TestTransaction> transactions = new ConcurrentHashMap<>();

    private volatile Transaction current;

    @After
    public void clearNodeName() {
        System.clearProperty(NODE_NAME_PROPERTY);
    }

    @Before
    public void setup() {
        HTTPTestServer.registerServicesHandler("common/v1/affinity", exchange -> exchange.setResponseCookie(new CookieImpl("JSESSIONID", "foo")));
        HTTPTestServer.registerServicesHandler("txn", new HttpRemoteTransactionService(new LocalTransactionContext(new LocalTransactionProvider() {
            @Override
            public TransactionManager getTransactionManager() {
                return new TransactionManager() {


                    @Override
                    public void begin() throws NotSupportedException, SystemException {

                    }

                    @Override
                    public void commit() throws RollbackException, HeuristicMixedException, HeuristicRollbackException, SecurityException, IllegalStateException, SystemException {

                    }

                    @Override
                    public void rollback() throws IllegalStateException, SecurityException, SystemException {

                    }

                    @Override
                    public void setRollbackOnly() throws IllegalStateException, SystemException {

                    }

                    @Override
                    public int getStatus() throws SystemException {
                        return 0;
                    }

                    @Override
                    public Transaction getTransaction() throws SystemException {
                        return current;
                    }

                    @Override
                    public void setTransactionTimeout(int seconds) throws SystemException {

                    }

                    @Override
                    public Transaction suspend() throws SystemException {
                        Transaction old = current;
                        current = null;
                        return old;
                    }

                    @Override
                    public void resume(Transaction tobj) throws InvalidTransactionException, IllegalStateException, SystemException {
                        current = tobj;
                    }
                };
            }

            @Override
            public XAImporter getXAImporter() {
                return new XAImporter() {

                    public ImportResult<?> findOrImportTransaction(Xid xid, int timeout) throws XAException {
                        TestTransaction existing = transactions.get(xid);

                        return new ImportResult<Transaction>(existing, new SubordinateTransactionControl() {
                            @Override
                            public void rollback() throws XAException {
                                try {
                                    existing.rollback();
                                } catch (SystemException e) {
                                    throw new RuntimeException(e);
                                }
                            }

                            @Override
                            public void end(int flags) throws XAException {

                            }

                            @Override
                            public void beforeCompletion() throws XAException {

                            }

                            @Override
                            public int prepare() throws XAException {
                                return 0;
                            }

                            @Override
                            public void forget() throws XAException {

                            }

                            @Override
                            public void commit(boolean onePhase) throws XAException {
                                commits.incrementAndGet();
                            }
                        }, false);
                    }

                    @Override
                    public ImportResult<?> findOrImportTransaction(Xid xid, int i, boolean b) throws XAException {
                        if (b && !transactions.containsKey(xid)) {
                            return null;
                        }
                        return findOrImportTransaction(xid, i);
                    }

                    @Override
                    public Transaction findExistingTransaction(Xid xid) throws XAException {
                        return transactions.get(xid);
                    }

                    @Override
                    public void commit(Xid xid, boolean onePhase) throws XAException {
                        throw new RuntimeException();
                    }

                    @Override
                    public void forget(Xid xid) throws XAException {
                        throw new RuntimeException();
                    }

                    @Override
                    public Xid[] recover(int flag, String parentName) throws XAException {
                        if (RECOVERY_PARENT.equals(parentName)) {
                            return new Xid[] { RECOVERED_XID };
                        }
                        throw new RuntimeException();
                    }
                };
            }

            @Override
            public Transaction createNewTransaction(int timeout) throws SystemException, SecurityException {
                TestTransaction testTransaction = new TestTransaction();
                transactions.put(testTransaction.getXid(), testTransaction);
                return testTransaction;
            }

            @Override
            public boolean isImported(@NotNull Transaction transaction) throws IllegalArgumentException {
                return false;
            }

            @Override
            public void registerInterposedSynchronization(@NotNull Transaction transaction, @NotNull Synchronization sync) throws IllegalArgumentException {

            }

            @Override
            public Object getResource(@NotNull Transaction transaction, @NotNull Object key) {
                return null;
            }

            @Override
            public void putResource(@NotNull Transaction transaction, @NotNull Object key, Object value) throws IllegalArgumentException {

            }

            @Override
            public Object putResourceIfAbsent(@NotNull final Transaction transaction, @NotNull final Object key, final Object value) throws IllegalArgumentException {
                return null;
            }

            @Override
            public boolean getRollbackOnly(@NotNull Transaction transaction) throws IllegalArgumentException {
                return false;
            }

            @Override
            public Object getKey(@NotNull Transaction transaction) throws IllegalArgumentException {
                return null;
            }

            @Override
            public void commitLocal(@NotNull Transaction transaction) throws RollbackException, HeuristicMixedException, HeuristicRollbackException, SecurityException, IllegalStateException, SystemException {

            }

            @Override
            public void rollbackLocal(@NotNull Transaction transaction) throws IllegalStateException, SystemException {

            }

            @Override
            public void dropLocal(@NotNull Transaction transaction) {

            }

            @Override
            public void dropRemote(@NotNull Transaction transaction) {
            }

            @Override
            public int getTimeout(@NotNull Transaction transaction) {
                return 0;
            }

            @Override
            public Xid getXid(@NotNull Transaction transaction) {
                return null;
            }

            @Override
            public String getNodeName() {
                return null;
            }

            @Override
            public <T> T getProviderInterface(Transaction transaction, Class<T> providerInterfaceType) {
                return providerInterfaceType.isInstance(transaction) ? (T) transaction : null;
            }
        }), localTransaction -> localTransaction.getProviderInterface(TestTransaction.class).getXid()).createHandler());


    }

    private InitialContext createContext() throws NamingException {
        Hashtable<String, String> env = new Hashtable<>();
        env.put(Context.INITIAL_CONTEXT_FACTORY, "org.wildfly.naming.client.WildFlyInitialContextFactory");
        env.put(Context.PROVIDER_URL, HTTPTestServer.getDefaultServerURL());
        return new InitialContext(env);
    }

    @Test
    public void testCreateTransaction() throws Exception {
        InitialContext ic = createContext();
        RemoteUserTransaction result = (RemoteUserTransaction) ic.lookup("txn:UserTransaction");
        result.begin();
        result.commit();

    }


    @Test
    public void testRecoverReachesTheServer() throws Exception {
        final HttpTargetContext targetContext =
                WildflyHttpContext.getCurrent().getTargetContext(new URI(HTTPTestServer.getDefaultServerURL()));
        final HttpRemoteTransactionPeer peer = new HttpRemoteTransactionPeer(targetContext, null, null);

        final Xid[] recovered = peer.recover(XAResource.TMSTARTRSCAN, RECOVERY_PARENT);

        assertEquals(1, recovered.length);
        assertEquals(RECOVERED_XID.getFormatId(), recovered[0].getFormatId());
        assertArrayEquals(RECOVERED_XID.getGlobalTransactionId(), recovered[0].getGlobalTransactionId());
    }

    /**
     * A node that is not the one the client addressed must refuse the commit without touching the transaction,
     * and the client must report a retryable failure, never "already finished" (XAER_NOTA).
     */
    @Test
    public void testCommitAddressedToAnotherNodeIsRefused() throws Exception {
        System.setProperty(NODE_NAME_PROPERTY, "node-b");
        final SubordinateTransactionControl control = pinnedControl("node-a");
        commits.set(0);

        try {
            control.commit(false);
            fail("A commit addressed to another node must not succeed");
        } catch (XAException e) {
            assertEquals(XAException.XAER_RMFAIL, e.errorCode);
            assertTrue(e.getMessage(), e.getMessage().startsWith(Constants.MISDIRECTED_REQUEST));
        }
        assertEquals("The refusing node must not have committed anything", 0, commits.get());
    }

    @Test
    public void testCommitAddressedToThisNodeIsServed() throws Exception {
        System.setProperty(NODE_NAME_PROPERTY, "node-a");
        final SubordinateTransactionControl control = pinnedControl("node-a");
        commits.set(0);

        control.commit(false);

        assertEquals(1, commits.get());
    }

    /** A request that names no node (an older client, or a transaction that was never pinned) is served as before. */
    @Test
    public void testCommitWithoutIntendedNodeIsServed() throws Exception {
        System.setProperty(NODE_NAME_PROPERTY, "node-b");
        final SubordinateTransactionControl control = pinnedControl(null);
        commits.set(0);

        control.commit(false);

        assertEquals(1, commits.get());
    }

    /** The client sends the commit again until the node it addressed answers. */
    @Test
    public void testRefusedCommitIsSentAgainUntilTheOwnerAnswers() throws Exception {
        System.setProperty(NODE_NAME_PROPERTY, "node-b");
        final SubordinateTransactionControl control = pinnedControl("node-a");
        commits.set(0);

        final Thread owner = new Thread(() -> {
            try {
                Thread.sleep(400);
            } catch (InterruptedException ignored) {
                return;
            }
            System.setProperty(NODE_NAME_PROPERTY, "node-a");
        });
        owner.start();
        try {
            control.commit(false);
        } finally {
            owner.join();
        }

        assertEquals("Exactly one attempt must have been served", 1, commits.get());
    }

    private SubordinateTransactionControl pinnedControl(final String route) throws Exception {
        final HttpTargetContext targetContext =
                WildflyHttpContext.getCurrent().getTargetContext(new URI(HTTPTestServer.getDefaultServerURL()));
        final TestTransaction transaction = new TestTransaction();
        transactions.put(transaction.getXid(), transaction);
        final Xid xid = transaction.getXid();
        if (route != null) {
            targetContext.setTransactionStickiness(HttpStickinessHelper.stickinessKey(xid.getFormatId(), xid.getGlobalTransactionId()), route, "session");
        }
        return new HttpRemoteTransactionPeer(targetContext, null, null).lookupXid(xid);
    }

    private static final class TestTransaction implements Transaction {

        private final Xid xid;

        private TestTransaction() {
            byte[] global = new byte[10];
            byte[] branch = new byte[10];
            new Random().nextBytes(global);
            new Random().nextBytes(branch);
            xid = new SimpleXid(1, global, branch);
            lastXid = xid;
        }


        @Override
        public void commit() throws RollbackException, HeuristicMixedException, HeuristicRollbackException, SecurityException, SystemException {

        }

        @Override
        public void rollback() throws IllegalStateException, SystemException {

        }

        @Override
        public void setRollbackOnly() throws IllegalStateException, SystemException {

        }

        @Override
        public int getStatus() throws SystemException {
            return 0;
        }

        @Override
        public boolean enlistResource(XAResource xaRes) throws RollbackException, IllegalStateException, SystemException {
            return false;
        }

        @Override
        public boolean delistResource(XAResource xaRes, int flag) throws IllegalStateException, SystemException {
            return false;
        }

        @Override
        public void registerSynchronization(Synchronization sync) throws RollbackException, IllegalStateException, SystemException {

        }

        public Xid getXid() {
            return xid;
        }
    }

}
