/*
 * Copyright 2026 Bad Monkey, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.badmonkey.agentspaces.springai.agent;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.a2aproject.sdk.grpc.utils.JSONRPCUtils;
import org.a2aproject.sdk.grpc.utils.ProtoUtils;
import org.a2aproject.sdk.jsonrpc.common.wrappers.A2ARequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.GetTaskRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.GetTaskResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendMessageRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendMessageResponse;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
import org.a2aproject.sdk.server.events.InMemoryQueueManager;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.requesthandlers.DefaultRequestHandler;
import org.a2aproject.sdk.server.tasks.InMemoryPushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.AgentSkill;
import org.a2aproject.sdk.transport.jsonrpc.handler.JSONRPCHandler;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * A partner agent outside the fleet, hosted the way the A2A Java SDK hosts one: its {@link DefaultRequestHandler}
 * and {@link JSONRPCHandler} behind a JDK HTTP server, for {@code SendMessage} and {@code GetTask} (srad/agentspaces-
 * springai-agent.md SAA-A-11). The card offers JSON-RPC only and no streaming.
 */
final class SdkA2aPartner implements AutoCloseable {

    private final HttpServer server;
    private final ExecutorService executor;
    private final JSONRPCHandler handler;
    private final AgentCard card;

    private SdkA2aPartner(HttpServer server, ExecutorService executor, JSONRPCHandler handler, AgentCard card) {
        this.server = server;
        this.executor = executor;
        this.handler = handler;
        this.card = card;
    }

    /** Starts a partner named {@code name} on a free port, answering with {@code agent}. */
    static SdkA2aPartner start(String name, AgentExecutor agent) throws IOException {
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        MainEventBus bus = new MainEventBus();
        InMemoryQueueManager queues = new InMemoryQueueManager(tasks, bus);
        MainEventBusProcessor processor = new MainEventBusProcessor(bus, tasks, (event, task) -> { }, queues);
        processor.start();
        DefaultRequestHandler requests = DefaultRequestHandler.builder().agentExecutor(agent).taskStore(tasks)
                .queueManager(queues).pushConfigStore(new InMemoryPushNotificationConfigStore())
                .mainEventBusProcessor(processor).executor(executor).eventConsumerExecutor(executor)
                .authorizationRequired(false) // an unauthenticated partner on loopback, for the test
                .build();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        AgentCard card = AgentCard.builder().name(name).description("A partner agent outside the fleet")
                .version("1.0.0").capabilities(AgentCapabilities.builder().streaming(false).build())
                .defaultInputModes(List.of("application/json", "text/plain"))
                .defaultOutputModes(List.of("application/json", "text/plain"))
                .skills(List.of(AgentSkill.builder().id(name).name(name).description("answers " + name)
                        .tags(List.of("partner")).build()))
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", url))).build();
        // The SDK's builder fixes the blocking waits at 5 s (agent) and 2 s (event consumption), configurable only
        // through its CDI config provider; a loaded build machine can pass 2 s, so this test host allows 30 s.
        for (String wait : new String[] {"agentCompletionTimeoutSeconds", "consumptionCompletionTimeoutSeconds"}) {
            try {
                java.lang.reflect.Field field = DefaultRequestHandler.class.getDeclaredField(wait);
                field.setAccessible(true);
                field.setInt(requests, 30);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("the A2A SDK's " + wait + " moved", e);
            }
        }
        JSONRPCHandler handler = new JSONRPCHandler(card, requests, executor);
        SdkA2aPartner partner = new SdkA2aPartner(server, executor, handler, card);
        server.createContext("/", partner::serve);
        server.setExecutor(executor);
        server.start();
        return partner;
    }

    AgentCard card() {
        return card;
    }

    private void serve(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String reply;
        Object id = null;
        try {
            A2ARequest<?> request = JSONRPCUtils.parseRequestBody(body, null);
            id = request.getId();
            ServerCallContext context = new ServerCallContext(UnauthenticatedUser.INSTANCE, new HashMap<>(), Set.of(),
                    exchange.getRequestHeaders().getFirst(org.a2aproject.sdk.common.A2AHeaders.A2A_VERSION));
            if (request instanceof SendMessageRequest send) {
                SendMessageResponse response = handler.onMessageSend(send, context);
                reply = response.getError() != null ? JSONRPCUtils.toJsonRPCErrorResponse(id, response.getError())
                        : JSONRPCUtils.toJsonRPCResultResponse(id,
                                ProtoUtils.ToProto.taskOrMessage(response.getResult()));
            } else if (request instanceof GetTaskRequest get) {
                GetTaskResponse response = handler.onGetTask(get, context);
                reply = response.getError() != null ? JSONRPCUtils.toJsonRPCErrorResponse(id, response.getError())
                        : JSONRPCUtils.toJsonRPCResultResponse(id, ProtoUtils.ToProto.task(response.getResult()));
            } else {
                reply = JSONRPCUtils.toJsonRPCErrorResponse(id,
                        new org.a2aproject.sdk.spec.MethodNotFoundError());
            }
        } catch (A2AError e) {
            reply = JSONRPCUtils.toJsonRPCErrorResponse(id, e);
        } catch (Exception e) {
            reply = JSONRPCUtils.toJsonRPCErrorResponse(id,
                    new org.a2aproject.sdk.spec.InternalError(String.valueOf(e.getMessage())));
        }
        byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    /**
     * The JSON-RPC transport this host provides, registered for the SDK's card check as its reference servers
     * register theirs.
     */
    public static final class JsonRpcTransport implements org.a2aproject.sdk.server.TransportMetadata {
        @Override
        public String getTransportProtocol() {
            return "JSONRPC";
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
