package com.popogonry.hackforge.labsession.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;

import com.popogonry.hackforge.TestcontainersConfiguration;
import com.popogonry.hackforge.challenge.TestChallenges;
import com.popogonry.hackforge.labsession.cluster.FakeLabCluster;
import com.popogonry.hackforge.labsession.cluster.LabCluster;
import com.popogonry.hackforge.labsession.service.ActivityTracker;
import com.popogonry.hackforge.user.TestBrowser;
import com.sun.net.httpserver.HttpServer;

/**
 * 공격 대상 gateway(ADR 022). 플랫폼 포트로 로그인한 브라우저(cookie 저장소)로 공격 대상 포트에 요청한다.
 * 공격 대상 앱은 JDK 내장 HTTP 서버로 흉내 내고 받은 요청을 기록한다
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TargetGatewayTests {

	static final int TARGET_PORT = freePort();

	@DynamicPropertySource
	static void targetPort(DynamicPropertyRegistry registry) {
		registry.add("hackforge.lab.target-port", () -> TARGET_PORT);
		registry.add("hackforge.lab.target-timeout", () -> "1s");
	}

	@TestBean
	LabCluster labCluster;

	static LabCluster labCluster() {
		return new FakeLabCluster();
	}

	@LocalServerPort
	int platformPort;

	@Autowired
	JdbcTemplate jdbcTemplate;

	@Autowired
	PasswordEncoder passwordEncoder;

	@Autowired
	ActivityTracker activityTracker;

	HttpServer app;

	/** 공격 대상 앱이 마지막으로 받은 요청 */
	final Map<String, String> received = new ConcurrentHashMap<>();

	/** 공격 대상 앱이 돌려줄 응답 헤더 */
	final Map<String, List<String>> appHeaders = new ConcurrentHashMap<>();

	volatile int appStatus = 200;

	volatile Duration appDelay = Duration.ZERO;

	long challengeId;

	@BeforeEach
	void setUp() throws IOException {
		((FakeLabCluster) labCluster).reset();
		jdbcTemplate.update("delete from lab_sessions");
		jdbcTemplate.update("delete from challenges");
		jdbcTemplate.update("delete from spring_session");
		jdbcTemplate.update("delete from users");
		challengeId = TestChallenges.insert(jdbcTemplate, "test-web", "테스트", "x:1");
		app = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		app.createContext("/", exchange -> {
			received.put("method", exchange.getRequestMethod());
			received.put("uri", exchange.getRequestURI().toString());
			received.put("host", String.valueOf(exchange.getRequestHeaders().getFirst("Host")));
			received.put("cookie", String.valueOf(exchange.getRequestHeaders().getFirst("Cookie")));
			received.put("xsrf", String.valueOf(exchange.getRequestHeaders().getFirst("X-XSRF-TOKEN")));
			received.put("body", new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
			try {
				Thread.sleep(appDelay);
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			appHeaders.forEach((name, values) -> exchange.getResponseHeaders().put(name, values));
			byte[] body = "<title>공격 대상</title>".getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(appStatus, appStatus == 302 ? -1 : body.length);
			if (appStatus != 302) {
				exchange.getResponseBody().write(body);
			}
			exchange.close();
		});
		app.start();
	}

	@AfterEach
	void tearDown() {
		app.stop(0);
	}

	static int freePort() {
		try (ServerSocket socket = new ServerSocket(0)) {
			return socket.getLocalPort();
		}
		catch (IOException e) {
			throw new IllegalStateException(e);
		}
	}

	TestBrowser login(String nickname) throws Exception {
		return TestBrowser.login(platformPort, jdbcTemplate, passwordEncoder, nickname);
	}

	HttpResponse<String> target(TestBrowser browser, String method, String path, String body) throws Exception {
		HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://localhost:" + TARGET_PORT + path))
			.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
		if (body != null) {
			req.header("Content-Type", "application/x-www-form-urlencoded");
		}
		return browser.http().send(req.build(), HttpResponse.BodyHandlers.ofString());
	}

	/** 그 학습자의 READY 세션. 공격 대상은 이 테스트의 가짜 앱 */
	long readySession(String nickname) {
		long id = jdbcTemplate.queryForObject("""
				insert into lab_sessions (user_id, challenge_id, image, status, status_changed_at, created_at, ready_at, last_activity_at)
				select id, ?, 'x:1', 'READY', now(), now(), now(), now() from users where nickname = ? returning id
				""", Long.class, challengeId, nickname);
		((FakeLabCluster) labCluster).setTargetPort(id, app.getAddress().getPort());
		return id;
	}

	/** 브라우저가 iframe 안에서 페이지를 옮길 때 붙이는 Fetch Metadata 헤더를 달아 공격 대상 포트로 요청한다 */
	HttpResponse<String> navigate(TestBrowser browser, String dest, String method, String path, String body)
			throws Exception {
		HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://localhost:" + TARGET_PORT + path))
			.header("Sec-Fetch-Dest", dest)
			.header("Sec-Fetch-Mode", dest.equals("image") ? "no-cors" : "navigate")
			.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
		if (body != null) {
			req.header("Content-Type", "application/x-www-form-urlencoded");
		}
		return browser.http().send(req.build(), HttpResponse.BodyHandlers.ofString());
	}

	/** ADR 035. iframe 안의 페이지 이동만 세션의 현재 경로로 남고, 실습 화면이 조회한다 */
	@Test
	void iframeNavigationBecomesTargetLocation() throws Exception {
		TestBrowser kim = login("kim");
		long id = readySession("kim");
		assertThat(kim.platform("GET", "/api/labs/" + id + "/target-location", null).statusCode()).isEqualTo(204);

		navigate(kim, "iframe", "GET", "/memos/1?x=%2F", null);
		navigate(kim, "iframe", "POST", "/memos/2/share", "user=lee");
		// 새 탭 이동과 하위 요청은 남기지 않는다
		navigate(kim, "document", "GET", "/new-tab", null);
		navigate(kim, "image", "GET", "/logo.png", null);
		target(kim, "GET", "/no-fetch-metadata", null);

		HttpResponse<String> res = kim.platform("GET", "/api/labs/" + id + "/target-location", null);
		assertThat(res.statusCode()).isEqualTo(200);
		assertThat(res.body()).contains("\"path\":\"/memos/2/share\"").contains("\"at\":");
	}

	@Test
	void targetLocationIsOnlyForOwner() throws Exception {
		TestBrowser kim = login("kim");
		long id = readySession("kim");
		navigate(kim, "iframe", "GET", "/memos/1", null);
		TestBrowser lee = login("lee");

		assertThat(lee.platform("GET", "/api/labs/" + id + "/target-location", null).statusCode()).isEqualTo(404);
	}

	/**
	 * 쉬던 연결이 끊긴 뒤의 POST(로그인, form 제출)도 넘어간다. port-forward 터널은 공격 대상 앱이 쉬던 연결을 닫아도
	 * gateway 쪽 연결을 닫지 않아서, 재사용한 연결로 보낸 요청이 응답 없이 끊긴다. JDK HttpClient는 이때 GET만 다시 보낸다.
	 * 가짜 앱은 연결마다 첫 요청에만 응답하고, 같은 연결로 온 다음 요청은 읽고 그냥 닫는다
	 */
	@Test
	void postOnStaleConnectionIsRetried() throws Exception {
		try (ServerSocket server = new ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())) {
			Thread.ofVirtual().start(() -> {
				while (!server.isClosed()) {
					try {
						java.net.Socket socket = server.accept();
						Thread.ofVirtual().start(() -> serveOnce(socket));
					}
					catch (IOException e) {
						return;
					}
				}
			});
			TestBrowser kim = login("kim");
			long id = readySession("kim");
			((FakeLabCluster) labCluster).setTargetPort(id, server.getLocalPort());

			assertThat(target(kim, "GET", "/login", null).statusCode()).isEqualTo(200);
			HttpResponse<String> post = target(kim, "POST", "/login", "username=guest&password=guest1234");

			assertThat(post.statusCode()).isEqualTo(200);
			assertThat(post.body()).isEqualTo("POST /login username=guest&password=guest1234");
		}
	}

	/** 첫 요청에 응답하고 연결을 열어 둔다. 같은 연결의 다음 요청은 읽고 응답 없이 닫는다 */
	private static void serveOnce(java.net.Socket socket) {
		try (socket) {
			var in = new java.io.BufferedInputStream(socket.getInputStream());
			String request = readRequest(in);
			// 실제 앱처럼 요청이 Connection: close면 close로 답한다
			boolean close = request.endsWith(" [close]");
			byte[] body = request.replace(" [close]", "").getBytes(StandardCharsets.UTF_8);
			socket.getOutputStream()
				.write(("HTTP/1.1 200 OK\r\nContent-Length: " + body.length + "\r\nConnection: "
						+ (close ? "close" : "keep-alive") + "\r\n\r\n")
					.getBytes(StandardCharsets.US_ASCII));
			socket.getOutputStream().write(body);
			socket.getOutputStream().flush();
			readRequest(in);
		}
		catch (IOException e) {
			// 끊긴 연결
		}
	}

	/** 요청 줄과 본문을 "메서드 경로 본문"으로 */
	private static String readRequest(java.io.BufferedInputStream in) throws IOException {
		StringBuilder head = new StringBuilder();
		while (!head.toString().endsWith("\r\n\r\n")) {
			int b = in.read();
			if (b < 0) {
				throw new IOException("closed");
			}
			head.append((char) b);
		}
		String[] lines = head.toString().split("\r\n");
		int length = 0;
		for (String line : lines) {
			if (line.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) {
				length = Integer.parseInt(line.substring(15).strip());
			}
		}
		boolean close = java.util.Arrays.stream(lines).anyMatch(line -> line.equalsIgnoreCase("connection: close"));
		String body = new String(in.readNBytes(length), StandardCharsets.UTF_8);
		String[] start = lines[0].split(" ");
		return start[0] + " " + start[1] + (body.isEmpty() ? "" : " " + body) + (close ? " [close]" : "");
	}

	@Test
	void forwardsPathQueryMethodBodyAndBrowserHost() throws Exception {
		TestBrowser kim = login("kim");
		readySession("kim");

		HttpResponse<String> res = target(kim, "POST", "/login.php?next=%2F", "username=admin&password=x");

		assertThat(res.statusCode()).isEqualTo(200);
		assertThat(res.body()).isEqualTo("<title>공격 대상</title>");
		assertThat(received).containsEntry("method", "POST")
			.containsEntry("uri", "/login.php?next=%2F")
			.containsEntry("body", "username=admin&password=x")
			.containsEntry("host", "localhost:" + TARGET_PORT);
	}

	/** 플랫폼 API 경로도 공격 대상으로 간다. 공격 대상 포트에서 플랫폼은 응답하지 않는다 */
	@Test
	void platformPathsAreForwardedToTarget() throws Exception {
		TestBrowser kim = login("kim");
		readySession("kim");

		HttpResponse<String> res = target(kim, "GET", "/api/me", null);

		assertThat(res.body()).isEqualTo("<title>공격 대상</title>");
		assertThat(received).containsEntry("uri", "/api/me");
	}

	/** 공격 대상 앱의 폼은 플랫폼 CSRF 헤더 없이 동작해야 한다 */
	@Test
	void noCsrfCheckOnTargetPort() throws Exception {
		TestBrowser kim = login("kim");
		readySession("kim");

		assertThat(target(kim, "POST", "/", "a=1").statusCode()).isEqualTo(200);
	}

	@Test
	void platformCookiesAndCsrfHeaderAreNotForwarded() throws Exception {
		TestBrowser kim = login("kim");
		readySession("kim");
		target(kim, "GET", "/", null);
		kim.addCookie("PHPSESSID", "app1");

		HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + TARGET_PORT + "/"))
			.header("X-XSRF-TOKEN", kim.cookie("XSRF-TOKEN"))
			.build();
		kim.http().send(req, HttpResponse.BodyHandlers.ofString());

		assertThat(received.get("cookie")).contains("PHPSESSID=app1")
			.doesNotContain("SESSION=")
			.doesNotContain("XSRF-TOKEN")
			.doesNotContain("HACKFORGE_TARGET_LAB");
		assertThat(received).containsEntry("xsrf", "null");
	}

	/** 공격 대상 앱은 플랫폼 cookie를 덮을 수 없고, iframe은 플랫폼 화면에서만 띄울 수 있다 */
	@Test
	void responseHeadersAreFiltered() throws Exception {
		TestBrowser kim = login("kim");
		readySession("kim");
		String platformSession = kim.cookie("SESSION");
		appHeaders.put("Set-Cookie", List.of("SESSION=evil; Path=/", "XSRF-TOKEN=evil; Path=/", "PHPSESSID=app1; Path=/"));
		appHeaders.put("X-Frame-Options", List.of("DENY"));

		HttpResponse<String> res = target(kim, "GET", "/", null);

		assertThat(res.headers().allValues("Set-Cookie")).noneMatch(c -> c.startsWith("SESSION=") || c.startsWith("XSRF-TOKEN="))
			.anyMatch(c -> c.startsWith("PHPSESSID=app1"));
		assertThat(kim.cookie("SESSION")).isEqualTo(platformSession);
		assertThat(res.headers().firstValue("X-Frame-Options")).isEmpty();
		assertThat(res.headers().allValues("Content-Security-Policy")).contains("frame-ancestors http://localhost:5173");
	}

	/** 실습이 바뀌면 이전 실습의 공격 대상 cookie를 지우고 넘기지 않는다 */
	@Test
	void cookiesFromPreviousLabAreCleared() throws Exception {
		TestBrowser kim = login("kim");
		kim.addCookie("PHPSESSID", "old");
		long id = readySession("kim");

		HttpResponse<String> first = target(kim, "GET", "/", null);

		assertThat(received.get("cookie")).doesNotContain("PHPSESSID");
		assertThat(first.headers().allValues("Set-Cookie")).anyMatch(c -> c.startsWith("PHPSESSID=;") && c.contains("Max-Age=0"))
			.anyMatch(c -> c.startsWith("HACKFORGE_TARGET_LAB=" + id + ";"));

		kim.addCookie("PHPSESSID", "new");
		target(kim, "GET", "/", null);
		assertThat(received.get("cookie")).contains("PHPSESSID=new");
	}

	/** redirect는 따라가지 않고 그대로 브라우저에 준다 */
	@Test
	void redirectIsPassedThrough() throws Exception {
		TestBrowser kim = login("kim");
		readySession("kim");
		appStatus = 302;
		appHeaders.put("Location", List.of("/welcome.php"));

		HttpResponse<String> res = target(kim, "GET", "/", null);

		assertThat(res.statusCode()).isEqualTo(302);
		assertThat(res.headers().firstValue("Location")).hasValue("/welcome.php");
	}

	@Test
	void anonymousGetsLoginPage() throws Exception {
		HttpResponse<String> res = target(TestBrowser.anonymous(platformPort), "GET", "/", null);

		assertThat(res.statusCode()).isEqualTo(401);
		assertThat(res.headers().firstValue("Content-Type")).hasValueSatisfying(t -> assertThat(t).startsWith("text/html"));
		assertThat(received).isEmpty();
	}

	/** 다른 학습자의 READY 세션이 있어도 자기 세션이 없으면 넘기지 않는다 */
	@Test
	void learnerWithoutReadySessionGetsNotReadyPage() throws Exception {
		login("kim");
		readySession("kim");
		TestBrowser lee = login("lee");

		assertThat(target(lee, "GET", "/", null).statusCode()).isEqualTo(409);
		assertThat(received).isEmpty();
	}

	@Test
	void unreachableTargetIsBadGateway() throws Exception {
		TestBrowser kim = login("kim");
		readySession("kim");
		app.stop(0);

		assertThat(target(kim, "GET", "/", null).statusCode()).isEqualTo(502);
	}

	@Test
	void slowTargetIsGatewayTimeout() throws Exception {
		TestBrowser kim = login("kim");
		readySession("kim");
		appDelay = Duration.ofSeconds(3);

		assertThat(target(kim, "GET", "/", null).statusCode()).isEqualTo(504);
	}

	@Test
	void targetRequestIsActivity() throws Exception {
		TestBrowser kim = login("kim");
		long id = readySession("kim");

		target(kim, "GET", "/", null);

		assertThat(activityTracker.latest(id)).isPresent();
	}

}
