package com.ahmadre.hinata.auth.social;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/**
 * A stand-in for Hinata Connect's server endpoints: answers what a test sets per path and records
 * every request with its headers and body, so a test can check what the server sent.
 */
final class FakeConnect {

	/** One answer: an HTTP status and a JSON body. */
	record Answer(int status, String body) {
	}

	/** One request as it arrived. */
	record Request(String path, String serverId, String serverSecret, String body) {
	}

	private final HttpServer server;
	private final Map<String, Answer> answers = new ConcurrentHashMap<>();
	private final List<Request> requests = new CopyOnWriteArrayList<>();
	private volatile long delayMillis;

	FakeConnect() {
		try {
			server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		}
		catch (IOException ex) {
			throw new IllegalStateException(ex);
		}
		server.createContext("/", this::handle);
		// A delayed answer must not hold up the next request.
		server.setExecutor(Executors.newCachedThreadPool());
		server.start();
	}

	String baseUrl() {
		return "http://127.0.0.1:" + server.getAddress().getPort();
	}

	void answer(String path, int status, String body) {
		answers.put(path, new Answer(status, body));
	}

	/** Every answer waits this long first, to stand for a gateway that does not answer in time. */
	void delay(long millis) {
		delayMillis = millis;
	}

	List<Request> requests(String path) {
		return requests.stream().filter(request -> request.path().equals(path)).toList();
	}

	void reset() {
		answers.clear();
		requests.clear();
		delayMillis = 0;
	}

	private void handle(HttpExchange exchange) throws IOException {
		String path = exchange.getRequestURI().getPath();
		String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
		requests.add(new Request(path, exchange.getRequestHeaders().getFirst("X-Server-Id"),
				exchange.getRequestHeaders().getFirst("X-Server-Secret"), body));
		if (delayMillis > 0) {
			try {
				Thread.sleep(delayMillis);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
		}
		Answer answer = answers.getOrDefault(path, new Answer(404, "{\"error\":\"not_found\"}"));
		byte[] bytes = answer.body() == null ? new byte[0] : answer.body().getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().set("Content-Type", "application/json");
		exchange.sendResponseHeaders(answer.status(), bytes.length == 0 ? -1 : bytes.length);
		if (bytes.length > 0) {
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(bytes);
			}
		}
		exchange.close();
	}
}
