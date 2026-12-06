package com.edupulse.ingestdynamic.support;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;

import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

/** A tiny local HTTP server that serves canned responses, for tests that need real HTTP. */
public final class StubServer implements AutoCloseable {

	private final HttpServer server;

	private final AtomicInteger requests = new AtomicInteger();

	private StubServer(HttpServer server) {
		this.server = server;
	}

	/** How many requests have reached the server, to prove a blocked URL was never contacted. */
	public int requests() {
		return requests.get();
	}

	private void context(String path, HttpHandler handler) {
		server.createContext(path, exchange -> {
			requests.incrementAndGet();
			handler.handle(exchange);
		});
	}

	public static StubServer start() throws IOException {
		HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.start();
		return new StubServer(server);
	}

	/** A port nothing is listening on, for connection-refused tests. */
	public static int unusedPort() throws IOException {
		try (ServerSocket socket = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
			return socket.getLocalPort();
		}
	}

	public void respond(String path, int status, String contentType, String body) {
		respond(path, status, contentType, body.getBytes(StandardCharsets.UTF_8));
	}

	/** Serves {@code body} at {@code path}, replacing an earlier response for the same path (a page that changed). */
	public void respond(String path, int status, String contentType, byte[] body) {
		try {
			server.removeContext(path);
		}
		catch (IllegalArgumentException notRegistered) {
			// first response for this path
		}
		context(path, exchange -> {
			exchange.getResponseHeaders().add("Content-Type", contentType);
			exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
			if (body.length > 0) {
				try (OutputStream out = exchange.getResponseBody()) {
					out.write(body);
				}
			}
			exchange.close();
		});
	}

	/** Answers after {@code delayMillis}, like a server that is slow to start responding. */
	public void respondAfter(String path, long delayMillis, String contentType, String body) {
		context(path, exchange -> {
			sleep(delayMillis);
			byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().add("Content-Type", contentType);
			exchange.sendResponseHeaders(200, bytes.length);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(bytes);
			}
			exchange.close();
		});
	}

	/**
	 * Sends the headers and a few bytes of a body that announces {@code announcedLength} bytes,
	 * then stalls for {@code stallMillis}: a server that drips its response (slowloris).
	 */
	public void respondThenStall(String path, String contentType, int announcedLength, long stallMillis) {
		context(path, exchange -> {
			exchange.getResponseHeaders().add("Content-Type", contentType);
			exchange.sendResponseHeaders(200, announcedLength);
			OutputStream out = exchange.getResponseBody();
			out.write("start".getBytes(StandardCharsets.UTF_8));
			out.flush();
			sleep(stallMillis);
			exchange.close();
		});
	}

	/** Sends a body of unknown length (chunked), so no Content-Length warns the client about its size. */
	public void respondChunked(String path, String contentType, byte[] body) {
		context(path, exchange -> {
			exchange.getResponseHeaders().add("Content-Type", contentType);
			exchange.sendResponseHeaders(200, 0);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(body);
			}
			exchange.close();
		});
	}

	/** Answers without a Content-Type header. */
	public void respondWithoutContentType(String path, String body) {
		context(path, exchange -> {
			byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(200, bytes.length);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(bytes);
			}
			exchange.close();
		});
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

	public int port() {
		return server.getAddress().getPort();
	}

	public void redirect(String path, String location) {
		context(path, exchange -> {
			exchange.getResponseHeaders().add("Location", location);
			exchange.sendResponseHeaders(302, -1);
			exchange.close();
		});
	}

	public String url(String path) {
		return "http://127.0.0.1:" + server.getAddress().getPort() + path;
	}

	@Override
	public void close() {
		server.stop(0);
	}

}
