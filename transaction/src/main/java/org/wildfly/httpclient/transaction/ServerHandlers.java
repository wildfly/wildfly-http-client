/*
 * JBoss, Home of Professional Open Source.
 * Copyright 2024 Red Hat, Inc., and individual contributors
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

import static java.lang.Boolean.parseBoolean;
import static io.undertow.util.Headers.CONTENT_TYPE;
import static org.wildfly.httpclient.common.ByteInputs.byteInputOf;
import static org.wildfly.httpclient.common.ByteOutputs.byteOutputOf;
import static org.wildfly.httpclient.common.HeadersHelper.getRequestHeader;
import static org.wildfly.httpclient.common.HeadersHelper.putResponseHeader;
import static org.wildfly.httpclient.transaction.Constants.MISDIRECTED_REQUEST;
import static org.wildfly.httpclient.transaction.Constants.NEW_TRANSACTION;
import static org.wildfly.httpclient.transaction.Constants.XID_LIST;
import static org.wildfly.httpclient.transaction.Constants.OPC_QUERY_PARAMETER;
import static org.wildfly.httpclient.transaction.Constants.RECOVERY_FLAGS;
import static org.wildfly.httpclient.transaction.Constants.RECOVERY_PARENT_NAME;
import static org.wildfly.httpclient.transaction.Constants.TIMEOUT;
import static org.wildfly.httpclient.transaction.Constants.XID;
import static org.wildfly.httpclient.transaction.Serializer.deserializeXid;
import static org.wildfly.httpclient.transaction.Serializer.serializeXid;
import static org.wildfly.httpclient.transaction.Serializer.serializeXidArray;

import javax.transaction.xa.XAException;
import io.undertow.server.HttpHandler;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.HttpString;
import org.jboss.marshalling.ByteInput;
import org.jboss.marshalling.ByteOutput;
import org.jboss.marshalling.Marshaller;
import org.jboss.marshalling.Unmarshaller;
import org.wildfly.common.function.ExceptionBiFunction;
import org.wildfly.httpclient.common.AbstractServerHttpHandler;
import org.wildfly.httpclient.common.ContentType;
import org.wildfly.httpclient.common.HttpMarshallerFactory;
import org.wildfly.httpclient.common.HttpStickinessHelper;
import org.wildfly.transaction.client.ImportResult;
import org.wildfly.transaction.client.LocalTransaction;
import org.wildfly.transaction.client.LocalTransactionContext;

import javax.transaction.xa.Xid;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Deque;
import java.util.function.Function;

/**
 * Utility class providing factory methods for creating server-side handlers of Remote TXN over HTTP protocol.
 *
 * @author <a href="mailto:ropalka@redhat.com">Richard Opalka</a>
 */
final class ServerHandlers {

    private final LocalTransactionContext ctx;
    private final Function<LocalTransaction, Xid> xidResolver;

    private ServerHandlers(final LocalTransactionContext ctx, final Function<LocalTransaction, Xid> xidResolver) {
        this.ctx = ctx;
        this.xidResolver = xidResolver;
    }

    static ServerHandlers newInstance(final LocalTransactionContext ctx, final Function<LocalTransaction, Xid> xidResolver) {
        return new ServerHandlers(ctx, xidResolver);
    }

    HttpHandler handlerOf(final RequestType requestType) {
        switch (requestType) {
            case UT_BEGIN:
                return new BeginHandler(ctx, xidResolver);
            case UT_COMMIT:
                return new UTCommitHandler(ctx);
            case UT_ROLLBACK:
                return new UTRollbackHandler(ctx);
            case XA_BEFORE_COMPLETION:
                return new XABeforeCompletionHandler(ctx);
            case XA_COMMIT:
                return new XACommitHandler(ctx);
            case XA_FORGET:
                return new XAForgetHandler(ctx);
            case XA_PREPARE:
                return new XAPrepHandler(ctx);
            case XA_RECOVER:
                return new XARecoveryHandler(ctx);
            case XA_ROLLBACK:
                return new XARollbackHandler(ctx);
            default:
                throw new IllegalStateException();
        }

    }

    private abstract static class AbstractTransactionHandler extends AbstractServerHttpHandler {
        protected final LocalTransactionContext ctx;
        protected final Function<LocalTransaction, Xid> xidResolver;

        private AbstractTransactionHandler(final LocalTransactionContext ctx) {
            this(ctx, null);
        }

        private AbstractTransactionHandler(final LocalTransactionContext ctx, final Function<LocalTransaction, Xid> xidResolver) {
            this.ctx = ctx;
            this.xidResolver = xidResolver;
        }

        @Override
        protected ContentType getRequiredContentType() {
            return XID;
        }

        @Override
        protected void processRequest(final HttpServerExchange exchange) throws Exception {
            refuseIfAddressedToAnotherNode(exchange);
            final HttpMarshallerFactory httpMarshallerFactory = getHttpMarshallerFactory(exchange);
            final Unmarshaller unmarshaller = httpMarshallerFactory.createUnmarshaller();
            final InputStream is = exchange.getInputStream();

            Xid simpleXid;
            try (ByteInput in = byteInputOf(is)) {
                unmarshaller.start(in);
                simpleXid = deserializeXid(unmarshaller);
                unmarshaller.finish();
            }

            final ImportResult<LocalTransaction> transaction = ctx.findOrImportTransaction(simpleXid, 0, true);
            if (transaction == null) {
                throw new XAException(XAException.XAER_NOTA);
            }
            transaction.getTransaction().performFunction((ExceptionBiFunction<ImportResult<LocalTransaction>, HttpServerExchange, Void, Exception>) (o, exchange2) -> {
                handleImpl(exchange2, o);
                return null;
            }, transaction, exchange);
        }

        protected void handleImpl(HttpServerExchange exchange, ImportResult<LocalTransaction> localTransactionImportResult) throws Exception {}

        /**
         * Refuses a request that the client addressed to another node, before it touches any transaction.
         * <p>
         * A load balancer is free to ignore the {@code StrictStickinessHost} header, so a request can reach
         * a node that does not hold the transaction. Such a node would otherwise answer {@code XAER_NOTA},
         * which a coordinator reads as "already finished". The refusal is an {@code XAER_RMFAIL}, which means
         * "try again", and the connection is closed so that the retry is balanced afresh.
         */
        private static void refuseIfAddressedToAnotherNode(final HttpServerExchange exchange) throws Exception {
            final String intendedNode = HttpStickinessHelper.getStrictStickinessHost(exchange);
            if (intendedNode == null) {
                return;
            }
            final String thisNode = System.getProperty("jboss.node.name");
            if (thisNode == null || intendedNode.equals(thisNode)) {
                return;
            }
            exchange.setPersistent(false);
            final XAException refusal = new XAException(MISDIRECTED_REQUEST + "addressed to node " + intendedNode + ", received by node " + thisNode);
            refusal.errorCode = XAException.XAER_RMFAIL;
            throw refusal;
        }
    }

    private static final class BeginHandler extends AbstractTransactionHandler {
        private BeginHandler(final LocalTransactionContext ctx, final Function<LocalTransaction, Xid> xidResolver) {
            super(ctx, xidResolver);
        }

        @Override
        protected ContentType getRequiredContentType() {
            return null;
        }

        @Override
        protected HttpString[] getRequiredRequestHeaders() {
            return new HttpString[] { TIMEOUT };
        }

        @Override
        protected void processRequest(final HttpServerExchange exchange) throws Exception {
            putResponseHeader(exchange, CONTENT_TYPE, NEW_TRANSACTION);

            final String timeoutString = getRequestHeader(exchange, TIMEOUT);
            final Integer timeout = Integer.parseInt(timeoutString);
            final LocalTransaction transaction = ctx.beginTransaction(timeout);
            final Xid xid = xidResolver.apply(transaction);
            final Marshaller marshaller = getHttpMarshallerFactory(exchange).createMarshaller();
            final ByteArrayOutputStream os = new ByteArrayOutputStream();

            try (ByteOutput out = byteOutputOf(os)) {
                marshaller.start(out);
                serializeXid(marshaller, xid);
                marshaller.finish();
            }
            exchange.getResponseSender().send(ByteBuffer.wrap(os.toByteArray()));
        }
    }

    private static final class XARecoveryHandler extends AbstractTransactionHandler {
        private XARecoveryHandler(final LocalTransactionContext ctx) {
            super(ctx);
        }

        @Override
        protected ContentType getRequiredContentType() {
            return null;
        }

        @Override
        protected HttpString[] getRequiredRequestHeaders() {
            return new HttpString[] { RECOVERY_PARENT_NAME, RECOVERY_FLAGS };
        }

        @Override
        protected void processRequest(final HttpServerExchange exchange) throws Exception {
            putResponseHeader(exchange, CONTENT_TYPE, XID_LIST);

            final String flagsString = getRequestHeader(exchange, RECOVERY_FLAGS);
            final int flags = Integer.parseInt(flagsString);
            final String parentName = getRequestHeader(exchange, RECOVERY_PARENT_NAME);
            final Xid[] recoveryList = ctx.getRecoveryInterface().recover(flags, parentName);
            final Marshaller marshaller = getHttpMarshallerFactory(exchange).createMarshaller();
            final ByteArrayOutputStream os = new ByteArrayOutputStream();

            try (ByteOutput out = byteOutputOf(os)) {
                marshaller.start(out);
                serializeXidArray(marshaller, recoveryList);
                marshaller.finish();
            }
            exchange.getResponseSender().send(ByteBuffer.wrap(os.toByteArray()));
        }
    }

    private static final class UTRollbackHandler extends AbstractTransactionHandler {
        private UTRollbackHandler(final LocalTransactionContext ctx) {
            super(ctx);
        }

        @Override
        protected void handleImpl(final HttpServerExchange exchange, final ImportResult<LocalTransaction> transaction) throws Exception {
            transaction.getTransaction().rollback();
        }
    }

    private static final class UTCommitHandler extends AbstractTransactionHandler {
        private UTCommitHandler(final LocalTransactionContext ctx) {
            super(ctx);
        }

        @Override
        protected void handleImpl(final HttpServerExchange exchange, final ImportResult<LocalTransaction> transaction) throws Exception {
            transaction.getTransaction().commit();
        }
    }

    private static final class XABeforeCompletionHandler extends AbstractTransactionHandler {
        private XABeforeCompletionHandler(final LocalTransactionContext ctx) {
            super(ctx);
        }

        @Override
        protected void handleImpl(final HttpServerExchange exchange, final ImportResult<LocalTransaction> transaction) throws Exception {
            transaction.getControl().beforeCompletion();
        }
    }

    private static final class XAForgetHandler extends AbstractTransactionHandler {
        private XAForgetHandler(final LocalTransactionContext ctx) {
            super(ctx);
        }

        @Override
        protected void handleImpl(final HttpServerExchange exchange, final ImportResult<LocalTransaction> transaction) throws Exception {
            transaction.getControl().forget();
        }
    }

    private static final class XAPrepHandler extends AbstractTransactionHandler {
        private XAPrepHandler(final LocalTransactionContext ctx) {
            super(ctx);
        }

        @Override
        protected void handleImpl(final HttpServerExchange exchange, final ImportResult<LocalTransaction> transaction) throws Exception {
            transaction.getControl().prepare();
        }
    }

    private static final class XARollbackHandler extends AbstractTransactionHandler {
        private XARollbackHandler(final LocalTransactionContext ctx) {
            super(ctx);
        }

        @Override
        protected void handleImpl(final HttpServerExchange exchange, final ImportResult<LocalTransaction> transaction) throws Exception {
            transaction.getControl().rollback();
        }
    }

    private static final class XACommitHandler extends AbstractTransactionHandler {
        private XACommitHandler(final LocalTransactionContext ctx) {
            super(ctx);
        }

        @Override
        protected void handleImpl(final HttpServerExchange exchange, final ImportResult<LocalTransaction> transaction) throws Exception {
            Deque<String> opc = exchange.getQueryParameters().get(OPC_QUERY_PARAMETER);
            boolean onePhase = false;
            if (opc != null && !opc.isEmpty()) {
                onePhase = parseBoolean(opc.poll());
            }
            transaction.getControl().commit(onePhase);
        }
    }
}
