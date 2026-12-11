/*
 * Copyright (c) 2010-2026 Contributors to the openHAB project
 *
 * See the NOTICE file(s) distributed with this work for additional
 * information.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package org.openhab.binding.mercedesme.internal.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.junit.jupiter.api.Test;
import org.openhab.binding.mercedesme.internal.config.AccountConfiguration;
import org.openhab.binding.mercedesme.internal.handler.AccountHandlerMock;
import org.openhab.core.i18n.LocaleProvider;
import org.openhab.core.test.storage.VolatileStorageService;

import com.daimler.mbcarkit.proto.Client.ClientMessage;
import com.daimler.mbcarkit.proto.VehicleCommands.CommandRequest;
import com.google.protobuf.ByteString;

/**
 * {@link WebsocketTest} regression tests for the missed-pong watchdog: a still-outstanding ping must not have
 * its timestamp reset by a later {@code doRefresh()} tick, and the {@code PONG_TIMEOUT_MS} boundary itself
 * counts as overdue.
 *
 * @author Bernd Weymann - Initial contribution
 */
@NonNullByDefault
public class WebsocketTest {

    private Websocket newConnectedWebsocket() {
        AccountHandlerMock accountHandler = new AccountHandlerMock();
        Websocket ws = new WebsocketMock(accountHandler, mock(HttpClient.class), new AccountConfiguration(),
                mock(LocaleProvider.class), new VolatileStorageService().getStorage(""));
        ws.onConnect(mock(Session.class));
        return ws;
    }

    @Test
    void sendPingDoesNotResetTimestampWhileAPingIsOutstanding() {
        Websocket ws = newConnectedWebsocket();
        ws.sendPing();
        Instant firstPingSentAt = ws.pingSentAt.get();
        assertNotNull(firstPingSentAt, "sendPing() must record a timestamp for the outstanding ping");

        // a later doRefresh() tick before any pong arrived must not restart the watchdog clock
        ws.sendPing();
        assertEquals(firstPingSentAt, ws.pingSentAt.get(),
                "sendPing() must not overwrite the timestamp of a still-outstanding ping");
    }

    @Test
    void handlePongClearsOutstandingPingSoTheNextSendPingStartsANewWatchdog() {
        Websocket ws = newConnectedWebsocket();
        ws.sendPing();
        assertNotNull(ws.pingSentAt.get());

        ws.onPong(ByteBuffer.allocate(0));
        assertNull(ws.pingSentAt.get(), "handlePong() (via onPong) must clear pingSentAt once a pong is received");

        ws.sendPing();
        assertNotNull(ws.pingSentAt.get(),
                "sendPing() must start tracking a new ping after the previous one was answered");
    }

    @Test
    void isPongOverdueUsesInclusiveTimeoutBoundary() {
        Websocket ws = newConnectedWebsocket();
        // exactly on the boundary: Duration.toMillis() truncates, so only ">=" catches it
        ws.pingSentAt.set(Instant.now().minusMillis(Websocket.PONG_TIMEOUT_MS));
        assertTrue(ws.isPongOverdue(), "a ping outstanding for exactly PONG_TIMEOUT_MS must count as overdue");
    }

    @Test
    void isPongOverdueFalseWhenNoPingIsOutstanding() {
        Websocket ws = newConnectedWebsocket();
        assertFalse(ws.isPongOverdue(), "no ping sent yet - nothing can be overdue");
    }

    /** A websocket that was not started: {@code disposed} is true, so the asynchronous refresh never polls. */
    private Websocket newIdleWebsocket() {
        return new WebsocketMock(new AccountHandlerMock(), mock(HttpClient.class), new AccountConfiguration(),
                mock(LocaleProvider.class), new VolatileStorageService().getStorage(""));
    }

    private static Session sessionThatCompletes(@Nullable Throwable failure) {
        Session session = mock(Session.class);
        doAnswer(invocation -> {
            Callback callback = invocation.getArgument(1);
            if (failure == null) {
                callback.succeed();
            } else {
                callback.fail(failure);
            }
            return null;
        }).when(session).sendBinary(any(ByteBuffer.class), any(Callback.class));
        return session;
    }

    @Test
    void whenWriteSucceedsThenListenerIsToldOnceAndTheMessageIsPolled() {
        Websocket ws = newIdleWebsocket();
        ws.onConnect(sessionThatCompletes(null));
        CommandWriteListener listener = mock(CommandWriteListener.class);
        ws.websocketAddCommand(ClientMessage.getDefaultInstance(), listener);

        assertTrue(ws.sendMessage(), "message submitted");
        assertFalse(ws.sendMessage(), "queue is empty");

        verify(listener, times(1)).onWritten();
        verifyNoMoreInteractions(listener);
    }

    @Test
    void whenWriteFailsAsynchronouslyThenListenerIsToldNotWrittenOnce() {
        Websocket ws = newIdleWebsocket();
        ws.onConnect(sessionThatCompletes(new IllegalStateException("write failed in test")));
        CommandWriteListener listener = mock(CommandWriteListener.class);
        ws.websocketAddCommand(ClientMessage.getDefaultInstance(), listener);

        assertTrue(ws.sendMessage(), "message handed to the session");
        assertFalse(ws.sendMessage(), "queue is empty");

        verify(listener, times(1)).onNotWritten();
        verifyNoMoreInteractions(listener);
    }

    @Test
    void whenThereIsNoSessionThenListenerIsToldNotWrittenAndTheMessageIsDropped() {
        Websocket ws = newIdleWebsocket();
        CommandWriteListener listener = mock(CommandWriteListener.class);
        ws.websocketAddCommand(ClientMessage.getDefaultInstance(), listener);

        assertFalse(ws.sendMessage(), "nothing submitted");
        assertFalse(ws.sendMessage(), "queue is empty");

        verify(listener, times(1)).onNotWritten();
        verifyNoMoreInteractions(listener);
    }

    @Test
    void whenTwoCommandsAreQueuedThenEachListenerBelongsToItsOwnMessageInQueueOrder() {
        Websocket ws = newIdleWebsocket();
        Session session = mock(Session.class);
        List<ByteBuffer> buffers = new ArrayList<>();
        doAnswer(invocation -> {
            buffers.add(invocation.getArgument(0));
            Callback callback = invocation.getArgument(1);
            if (buffers.size() == 1) {
                callback.succeed();
            } else {
                callback.fail(new IllegalStateException("write failed in test"));
            }
            return null;
        }).when(session).sendBinary(any(ByteBuffer.class), any(Callback.class));
        ws.onConnect(session);
        CommandWriteListener first = mock(CommandWriteListener.class);
        CommandWriteListener second = mock(CommandWriteListener.class);
        ClientMessage firstMessage = commandMessage("first");
        ClientMessage secondMessage = commandMessage("second");
        ws.websocketAddCommand(firstMessage, first);
        ws.websocketAddCommand(secondMessage, second);

        assertTrue(ws.sendMessage(), "first message submitted");
        verify(first, times(1)).onWritten();
        verifyNoInteractions(second);
        assertTrue(ws.sendMessage(), "second message submitted");

        verify(second, times(1)).onNotWritten();
        verifyNoMoreInteractions(first, second);
        assertEquals(List.of(firstMessage.toByteString(), secondMessage.toByteString()),
                buffers.stream().map(ByteString::copyFrom).toList(), "messages written in queue order");
    }

    private static ClientMessage commandMessage(String requestId) {
        return ClientMessage.newBuilder().setCommandRequest(CommandRequest.newBuilder().setRequestId(requestId))
                .build();
    }

    @Test
    void whenTheMessageStaysQueuedThenListenerIsNotCalled() {
        Websocket ws = newIdleWebsocket();
        ws.onConnect(sessionThatCompletes(null));
        CommandWriteListener listener = mock(CommandWriteListener.class);

        ws.websocketAddCommand(ClientMessage.getDefaultInstance(), listener);

        verifyNoInteractions(listener);
    }
}
