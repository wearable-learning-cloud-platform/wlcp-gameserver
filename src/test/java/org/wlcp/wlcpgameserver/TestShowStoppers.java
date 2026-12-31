package org.wlcp.wlcpgameserver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.messaging.simp.SimpAttributes;
import org.springframework.messaging.simp.SimpAttributesContextHolder;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.wlcp.wlcpgameserver.controller.GameInstanceController;
import org.wlcp.wlcpgameserver.controller.V2.GameInstanceControllerV2;
import org.wlcp.wlcpgameserver.datamodel.master.GameInstance;
import org.wlcp.wlcpgameserver.dto.EditorGameDto;
import org.wlcp.wlcpgameserver.dto.GameDto;
import org.wlcp.wlcpgameserver.dto.StartDebugGameInstanceDto;
import org.wlcp.wlcpgameserver.dto.StartGameInstanceDto;
import org.wlcp.wlcpgameserver.dto.StopGameInstanceDto;
import org.wlcp.wlcpgameserver.dto.UsernameDto;
import org.wlcp.wlcpgameserver.dto.messages.ConnectRequestMessage;
import org.wlcp.wlcpgameserver.dto.messages.ConnectResponseMessage.Code;
import org.wlcp.wlcpgameserver.dto.messages.DisplayTextMessage;
import org.wlcp.wlcpgameserver.dto.messages.KeyboardInputMessage;
import org.wlcp.wlcpgameserver.dto.messages.SingleButtonPressMessage;
import org.wlcp.wlcpgameserver.feignclient.EditorGameFeignClient;
import org.wlcp.wlcpgameserver.feignclient.GameFeignClient;
import org.wlcp.wlcpgameserver.feignclient.MetricsFeignClient;
import org.wlcp.wlcpgameserver.feignclient.TranspilerFeignClient;
import org.wlcp.wlcpgameserver.feignclient.UsernameFeignClient;
import org.wlcp.wlcpgameserver.feignclient.dto.LogEventGamePlayerDto;
import org.wlcp.wlcpgameserver.feignclient.dto.LogEventGamePlayerServerEventDto;
import org.wlcp.wlcpgameserver.feignclient.dto.StartLoggingGameInstanceDto;
import org.wlcp.wlcpgameserver.repository.GameInstanceRepository;
import org.wlcp.wlcpgameserver.service.impl.AbandonedGameService;
import org.wlcp.wlcpgameserver.service.impl.GameInstanceService;

/**
 * The show stoppers and abandoned games in TODO.md, by their numbers there. Uses the real services and an in-memory
 * database. The other servers and the phones are pretend.
 */
@SpringBootTest(properties = { "eureka.client.enabled=false", "spring.datasource.url=jdbc:h2:mem:showstoppers" })
@Timeout(60)
class TestShowStoppers {

	private static final String BUTTON = "this.state = vm.SingleButtonPress(['1'], [NEXT], ['', '', '', '']);";

	@Autowired private GameInstanceController v1;
	@Autowired private GameInstanceControllerV2 v2;
	@Autowired private AbandonedGameService abandoned;
	@Autowired private ApplicationContext context;
	@MockitoSpyBean private GameInstanceRepository repository;
	@MockitoBean private GameFeignClient games;
	@MockitoBean private EditorGameFeignClient editorGames;
	@MockitoBean private UsernameFeignClient usernames;
	@MockitoBean private TranspilerFeignClient transpiler;
	@MockitoBean private MetricsFeignClient metrics;
	@MockitoBean private SimpMessagingTemplate phones;

	private final List<String> texts = new CopyOnWriteArrayList<>();
	private final List<String> ended = new CopyOnWriteArrayList<>();
	private final ConcurrentHashMap<String, Integer> sent = new ConcurrentHashMap<>();
	private final ExecutorService threads = Executors.newCachedThreadPool();

	@BeforeEach
	void setUp() {
		when(games.getGame(anyString(), anyString())).thenAnswer(call -> {
			GameDto game = new GameDto();
			game.gameId = call.getArgument(0);
			game.teamCount = 2;
			game.playersPerTeam = 3;
			return game;
		});
		when(editorGames.getGame(anyString(), anyString())).thenAnswer(call -> {
			EditorGameDto game = new EditorGameDto();
			game.id = call.getArgument(0);
			game.teamCount = 2;
			game.playerCount = 3;
			return game;
		});
		when(usernames.getUsername(anyString(), anyString())).thenAnswer(call -> {
			UsernameDto username = new UsernameDto();
			username.usernameId = call.getArgument(0);
			return username;
		});
		when(metrics.startLoggingGameInstance(any())).thenAnswer(call -> {
			StartLoggingGameInstanceDto started = call.getArgument(0);
			started.id = 99;
			return started;
		});
		doAnswer(call -> {
			String destination = call.getArgument(0);
			sent.merge(destination.split("/")[4], 1, Integer::sum);
			if(call.getArgument(1) instanceof DisplayTextMessage text) { texts.add(text.displayText); }
			if(destination.contains("/gameEnded/")) { ended.add(destination); }
			return null;
		}).when(phones).convertAndSend(anyString(), any(Object.class));
	}

	@AfterEach
	void tearDown() {
		for(GameInstanceService instance : v1.gameInstances) {
			instance.shutdown();
		}
		v1.gameInstances.clear();
		repository.deleteAll();
		threads.shutdownNow();
	}

	/** The start state goes to state 1. The others are given as script, with vm for the player's VM. */
	private void script(String... states) {
		StringBuilder names = new StringBuilder("var states = { START_STATE_0 : 0");
		StringBuilder functions = new StringBuilder("S0 : function() { this.state = 1; }");
		for(int i = 1; i <= states.length; i++) {
			names.append(", OUTPUT_STATE_").append(i).append(" : ").append(i);
			functions.append(",\nS").append(i).append(" : function() { var vm = this.playerVM; ").append(states[i - 1]).append(" }");
		}
		String script = names + " };\nvar FSMGame = { gameInstanceId : 0, team : 0, player : 0, playerVM : null, running : true, state : 0, oldState : null, score : 0,\n"
			+ "start : function() { while(this.running) { if(this.state != -1) { this.oldState = this.state; this['S' + this.state](); } else { this.running = false; } } },\n"
			+ functions + " };\n"
			+ "var SetGameVariables = function(id, team, player, playerVM) { FSMGame.team = team; FSMGame.player = player; FSMGame.playerVM = playerVM; };";
		when(transpiler.transpileGame(anyString(), anyBoolean())).thenReturn(script);
		when(transpiler.transpileEditorGame(anyString(), anyString())).thenReturn(script);
	}

	private ResponseEntity<Object> start() throws InterruptedException {
		StartGameInstanceDto start = new StartGameInstanceDto();
		start.gameId = "game";
		start.usernameId = "teacher";
		return v1.startGameInstance(start);
	}

	private GameInstanceService started() throws InterruptedException {
		ResponseEntity<Object> response = start();
		assertEquals(HttpStatus.OK, response.getStatusCode());
		return v1.gameInstances.get(v1.gameInstances.size() - 1);
	}

	private static Code connect(GameInstanceService game, String username, int team, int player) {
		SimpAttributesContextHolder.setAttributes(new SimpAttributes("session-" + username, new ConcurrentHashMap<>()));
		ConnectRequestMessage connect = new ConnectRequestMessage();
		connect.usernameId = username;
		connect.team = team;
		connect.player = player;
		return game.userConnect(connect).code;
	}

	private static void press(GameInstanceService service, GameInstanceService game) {
		SingleButtonPressMessage press = new SingleButtonPressMessage();
		press.buttonPress = 1;
		service.singleButtonPress(game.getGameInstance().getGameInstanceId(), "ann", 0, 0, press);
	}

	private static StopGameInstanceDto stop(GameInstanceService game) {
		StopGameInstanceDto stop = new StopGameInstanceDto();
		stop.gameInstanceId = game.getGameInstance().getGameInstanceId();
		return stop;
	}

	private static void waitUntil(BooleanSupplier condition) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while(!condition.getAsBoolean()) {
			assertTrue(System.nanoTime() < deadline, "Waited 5 seconds");
			Thread.sleep(5);
		}
	}

	private <T> T within(int seconds, Callable<T> call) throws Exception {
		return threads.submit(call).get(seconds, TimeUnit.SECONDS);
	}

	private static String text(String text) {
		return "vm.DisplayText('" + text + "'); ";
	}

	// 1

	@Test
	void item1_gamesStartWithoutMetrics() throws Exception {
		script(text("Hello") + BUTTON.replace("NEXT", "-1"));
		doThrow(new RuntimeException("Metrics is down")).when(metrics).startLoggingGameInstance(any());
		GameInstanceService game = within(5, this::started);
		assertEquals(Code.SUCCESS, connect(game, "ann", 0, 0));
		waitUntil(() -> texts.contains("Hello") && sent.containsKey("singleButtonPressRequest"));
		press(game, game);
		waitUntil(() -> ended.size() == 1);
		StartGameInstanceDto start = new StartGameInstanceDto();
		start.gameId = "game";
		start.usernameId = "teacher";
		assertEquals(HttpStatus.OK, within(5, () -> v2.startGameInstance(start, "token")).getStatusCode());
	}

	@Test
	void item1_aFailedStartIsReportedAndLeavesNothing() throws Exception {
		when(transpiler.transpileGame(anyString(), anyBoolean())).thenThrow(new RuntimeException("Transpiler is down"));
		assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, within(5, this::start).getStatusCode());
		StartDebugGameInstanceDto debug = new StartDebugGameInstanceDto();
		debug.gameId = "game";
		debug.usernameId = "teacher";
		debug.archivedGame = false;
		debug.restart = false;
		//The second time must not find the first (item 19)
		for(int i = 0; i < 2; i++) {
			ResponseEntity<Integer> response = within(5, () -> v1.startDebugGameInstance(debug));
			assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
			assertEquals(-1, response.getBody());
		}
		assertTrue(v1.gameInstances.isEmpty());
		assertEquals(0, repository.count());
	}

	@Test
	void item1_aScriptThatDoesNotLoadOrADatabaseErrorFailsTheStart() throws Exception {
		when(transpiler.transpileEditorGame(anyString(), anyString())).thenReturn("var FSMGame = {");
		StartGameInstanceDto start = new StartGameInstanceDto();
		start.gameId = "game";
		start.usernameId = "teacher";
		assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, within(5, () -> v2.startGameInstance(start, "token")).getStatusCode());
		assertEquals(0, repository.count());

		script(BUTTON.replace("NEXT", "-1"));
		doThrow(new RuntimeException("Database is down")).when(repository).save(any());
		try {
			assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, within(5, this::start).getStatusCode());
		} finally {
			reset(repository);
		}
		assertTrue(v1.gameInstances.isEmpty());
	}

	// 2

	@Test
	void item2_theVariablesAreReadyAndSurviveABadExpression() throws Exception {
		script("if(this.player == 1) { vm.setGlobalVariable('FSMGame.score +'); } "
			+ "vm.DisplayText('Score ' + vm.getGlobalVariable('score')); " + BUTTON.replace("NEXT", "-1"));
		for(int i = 0; i < 5; i++) {
			texts.clear();
			ended.clear();
			GameInstanceService game = started();
			connect(game, "ann", 0, 0);
			//Item 4: a script error ends the game, rather than freezing the screen
			waitUntil(() -> ended.size() == 1);
			connect(game, "bob", 0, 1);
			waitUntil(() -> texts.equals(List.of("Score 0")));
		}
	}

	// 3

	@Test
	void item3_startingAGameDoesNotDisturbOthers() throws Exception {
		script(BUTTON.replace("NEXT", "1"));
		GameInstanceService game = started();
		connect(game, "ann", 0, 0);
		AtomicBoolean stop = new AtomicBoolean();
		Future<Integer> lookups = threads.submit(() -> {
			int count = 0;
			while(!stop.get()) {
				v1.getPlayerUserMap(-1);
				count++;
			}
			return count;
		});
		for(int i = 0; i < 20; i++) {
			started();
		}
		stop.set(true);
		assertTrue(lookups.get(5, TimeUnit.SECONDS) > 100);
	}

	// 4

	@Test
	void item4_inputsAtAnyMomentDoNotEndTheGame() throws Exception {
		script(BUTTON.replace("NEXT", "2"), "this.state = vm.KeyboardInput([''], [1]);");
		GameInstanceService game = started();
		connect(game, "ann", 0, 0);
		long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
		List<Future<?>> inputs = new ArrayList<>();
		for(int i = 0; i < 2; i++) {
			inputs.add(threads.submit(() -> {
				while(System.nanoTime() < until) {
					press(game, game);
				}
			}));
			inputs.add(threads.submit(() -> {
				KeyboardInputMessage typed = new KeyboardInputMessage();
				typed.keyboardInput = "x";
				while(System.nanoTime() < until) {
					game.keyboardInput(game.getGameInstance().getGameInstanceId(), "ann", 0, 0, typed);
				}
			}));
		}
		for(Future<?> input : inputs) {
			input.get(20, TimeUnit.SECONDS);
		}
		assertEquals(List.of(), ended);
		int prompts = sent.get("singleButtonPressRequest");
		assertTrue(prompts > 100, "Only " + prompts);
		//It still answers. It may be waiting for either, and drops what comes before it asks
		KeyboardInputMessage typed = new KeyboardInputMessage();
		typed.keyboardInput = "x";
		waitUntil(() -> {
			press(game, game);
			game.keyboardInput(game.getGameInstance().getGameInstanceId(), "ann", 0, 0, typed);
			return sent.get("singleButtonPressRequest") > prompts + 1;
		});
	}

	// 5

	@Test
	void item5_reconnectingRightAfterAnAnswerReturnsAndKeepsOneVM() throws Exception {
		script("vm.setGlobalVariable('FSMGame.score += 1'); " + BUTTON.replace("NEXT", "1"));
		GameInstanceService game = started();
		connect(game, "ann", 0, 0);
		waitUntil(() -> sent.containsKey("singleButtonPressRequest"));
		for(int i = 0; i < 50; i++) {
			assertEquals(Code.RECONNECT, within(2, () -> {
				press(game, game);
				return connect(game, "ann", 0, 0);
			}));
		}
		String vm = "WLCP-game-" + game.getGameInstance().getGameInstanceId() + "-ann";
		assertEquals(1, Thread.getAllStackTraces().keySet().stream().filter(thread -> thread.getName().startsWith(vm)).count());
	}

	@Test
	void item5_reconnectingAfterTheEndShowsTheLastState() throws Exception {
		//Ends with a time-out, which is item 11
		script(text("Bye") + "vm.Timer(1, -1); " + BUTTON.replace("NEXT", "-1"));
		GameInstanceService game = started();
		connect(game, "ann", 0, 0);
		waitUntil(() -> ended.size() == 1);
		assertEquals(Code.RECONNECT, within(2, () -> connect(game, "ann", 0, 0)));
		waitUntil(() -> texts.equals(List.of("Bye", "Bye")));
		waitUntil(() -> sent.get("singleButtonPressRequest") == 2);
		press(game, game);
		waitUntil(() -> ended.size() == 2);
	}

	// 6

	@Test
	void item6_aTimeOutOnlyAppliesToItsOwnState() throws Exception {
		script(text("First") + "vm.Timer(1, 3); " + BUTTON.replace("NEXT", "2"), text("Second") + BUTTON.replace("NEXT", "3"), text("Third") + BUTTON.replace("NEXT", "-1"));
		GameInstanceService game = started();
		connect(game, "ann", 0, 0);
		waitUntil(() -> sent.containsKey("singleButtonPressRequest"));
		press(game, game);
		Thread.sleep(1500);
		assertEquals(List.of("First", "Second"), texts);
	}

	// 7

	@Test
	void item7_stoppingTellsEveryPlayerAndDeletesTheGame() throws Exception {
		script(BUTTON.replace("NEXT", "1"));
		for(int i = 0; i < 12; i++) {
			ended.clear();
			GameInstanceService game = started();
			for(int player = 0; player < 6; player++) {
				connect(game, "user" + player, player / 3, player % 3);
			}
			//Half of them before the engines are ready
			if(i % 2 == 0) { Thread.sleep(200); }
			assertEquals(HttpStatus.OK, v1.stopGameInstance(stop(game)).getStatusCode());
			assertEquals(6, ended.size());
			assertEquals(0, repository.count());
		}
	}

	@Test
	void item7_aPlayerCanLeaveStraightAway() throws Exception {
		script(BUTTON.replace("NEXT", "1"));
		GameInstanceService game = started();
		connect(game, "ann", 0, 0);
		game.userDisconnect(0, 0);
		waitUntil(() -> ended.size() == 1);
		assertEquals(Code.SUCCESS, connect(game, "bob", 0, 0));
	}

	@Test
	void item7_aFailedStopCanBeTriedAgain() throws Exception {
		script(BUTTON.replace("NEXT", "1"));
		StartGameInstanceDto start = new StartGameInstanceDto();
		start.gameId = "game";
		start.usernameId = "teacher";
		v2.startGameInstance(start, "token");
		GameInstanceService game = v1.gameInstances.get(0);
		connect(game, "ann", 0, 0);
		doThrow(new RuntimeException("Database is down")).when(repository).delete(any(GameInstance.class));
		try {
			assertThrows(RuntimeException.class, () -> v2.stopGameInstance(stop(game)));
		} finally {
			reset(repository);
		}
		assertEquals(1, ended.size());
		assertEquals(HttpStatus.OK, v2.stopGameInstance(stop(game)).getStatusCode());
		assertEquals(0, repository.count());
		assertTrue(v1.gameInstances.isEmpty());
		assertEquals(HttpStatus.NOT_FOUND, v2.stopGameInstance(stop(game)).getStatusCode());
	}

	@Test
	void item7_stoppingEndsDelaysAndStatesThatWaitForNothing() throws Exception {
		script("if(this.player == 1) { vm.Delay(60); } else { vm.DisplayText('Again'); }");
		GameInstanceService game = started();
		connect(game, "ann", 0, 0);
		connect(game, "bob", 0, 1);
		waitUntil(() -> texts.size() > 5 && sent.containsKey("timerDurationRequest"));
		long before = System.nanoTime();
		v1.stopGameInstance(stop(game));
		assertTrue(System.nanoTime() - before < TimeUnit.SECONDS.toNanos(2));
		assertEquals(2, ended.size());
	}

	@Test
	void item13_noOneCanJoinAStoppedGame() throws Exception {
		script(BUTTON.replace("NEXT", "1"));
		GameInstanceService game = started();
		v1.stopGameInstance(stop(game));
		assertEquals(Code.FAIL, connect(game, "ann", 0, 0));
		assertEquals(0, repository.count());
	}

	// 8

	@Test
	void item8_metricsGetsTheStateFromTheVM() throws Exception {
		script(text("Hello") + BUTTON.replace("NEXT", "-1"));
		connect(started(), "ann", 0, 0);
		ArgumentCaptor<LogEventGamePlayerDto> logged = ArgumentCaptor.forClass(LogEventGamePlayerDto.class);
		waitUntil(() -> sent.containsKey("singleButtonPressRequest"));
		verify(metrics, timeout(5000).atLeast(5)).logEventGamePlayer(logged.capture());
		verify(metrics, atLeastOnce()).startLoggingGameInstance(any());
		List<LogEventGamePlayerServerEventDto> events = logged.getAllValues().stream()
			.filter(LogEventGamePlayerServerEventDto.class::isInstance).map(LogEventGamePlayerServerEventDto.class::cast).toList();
		assertFalse(events.isEmpty());
		for(LogEventGamePlayerServerEventDto event : events) {
			assertEquals(1, event.state);
			assertEquals(0, event.oldState);
			assertEquals("OUTPUT_STATE_1", event.stateName);
			assertTrue(event.running);
		}
	}

	// 9

	@Test
	void item9_onlyOneOfTwoSimultaneousPlayersGetsThePlace() throws Exception {
		script(BUTTON.replace("NEXT", "1"));
		for(int i = 0; i < 20; i++) {
			GameInstanceService game = started();
			//First two users for one place, then one user twice
			List<Code> twoUsers = race(() -> connect(game, "ann", 0, 0), () -> connect(game, "bob", 0, 0));
			assertEquals(List.of(Code.SUCCESS, Code.FAIL), twoUsers);
			List<Code> twice = race(() -> connect(game, "cat", 1, 0), () -> connect(game, "cat", 1, 1));
			assertEquals(List.of(Code.SUCCESS, Code.RECONNECT), twice);
			assertEquals(2, game.getPlayerUserList().size());
			game.shutdown();
			v1.gameInstances.remove(game);
		}
	}

	private List<Code> race(Callable<Code> one, Callable<Code> two) throws Exception {
		CyclicBarrier barrier = new CyclicBarrier(2);
		Future<Code> first = threads.submit(() -> { barrier.await(); return one.call(); });
		Future<Code> second = threads.submit(() -> { barrier.await(); return two.call(); });
		return List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)).stream().sorted().toList();
	}

	// 14

	private static final long UNUSED = TimeUnit.MILLISECONDS.toNanos(400);

	@Test
	void item14_anAbandonedGameIsStoppedAndForgotten() throws Exception {
		script(BUTTON.replace("NEXT", "1"));
		GameInstanceService game = started();
		GameInstanceService neverJoined = started();
		connect(game, "ann", 0, 0);
		connect(game, "bob", 0, 1);
		assertTrue(game.sessionDisconnected("session-ann"));
		Thread.sleep(500);
		//Bob is still connected, but no one ever joined the other game
		abandoned.stopAbandonedGames(UNUSED);
		assertEquals(List.of(game), v1.gameInstances);
		assertEquals(1, repository.count());

		game.sessionDisconnected("session-bob");
		//Only just left
		abandoned.stopAbandonedGames(UNUSED);
		assertEquals(List.of(game), v1.gameInstances);
		Thread.sleep(500);
		abandoned.stopAbandonedGames(UNUSED);
		assertTrue(v1.gameInstances.isEmpty());
		assertEquals(0, repository.count());
		assertEquals(2, ended.size());
		//The games' and players' threads are gone
		waitUntil(() -> Thread.getAllStackTraces().keySet().stream().noneMatch(thread -> thread.getName().startsWith("WLCP-game-")));
		assertFalse(neverJoined.isAlive());
	}

	@Test
	void item14_comingBackOrUsingTheGameKeepsIt() throws Exception {
		script(BUTTON.replace("NEXT", "1"));
		GameInstanceService game = started();
		connect(game, "ann", 0, 0);
		game.sessionDisconnected("session-ann");
		Thread.sleep(500);
		//Back just before the check.
		connect(game, "ann", 0, 0);
		Thread.sleep(500);
		abandoned.stopAbandonedGames(UNUSED);
		assertEquals(List.of(game), v1.gameInstances);

		game.sessionDisconnected("session-ann");
		Thread.sleep(500);
		press(game, game);
		abandoned.stopAbandonedGames(UNUSED);
		assertEquals(List.of(game), v1.gameInstances);
		Thread.sleep(500);
		v1.playersAvailable(game.getGameInstance().getGameInstanceId(), "bob");
		abandoned.stopAbandonedGames(UNUSED);
		assertEquals(List.of(game), v1.gameInstances);
		assertEquals(List.of(), ended);
	}

	@Test
	void item14_aFailureDoesNotStopOtherGamesAndIsTriedAgain() throws Exception {
		script(BUTTON.replace("NEXT", "1"));
		GameInstanceService first = started();
		started();
		doThrow(new RuntimeException("Database is down")).when(repository).delete(first.getGameInstance());
		try {
			abandoned.stopAbandonedGames(0);
			assertEquals(List.of(first), v1.gameInstances);
		} finally {
			reset(repository);
		}
		//Even though it isn't old enough by this limit, as it is already closed
		abandoned.stopAbandonedGames(TimeUnit.HOURS.toNanos(1));
		assertTrue(v1.gameInstances.isEmpty());
		assertEquals(0, repository.count());
	}

	@Test
	void item14_aManualStopAtTheSameTimeIsHarmless() throws Exception {
		script(BUTTON.replace("NEXT", "1"));
		for(int i = 0; i < 10; i++) {
			GameInstanceService game = started();
			CyclicBarrier barrier = new CyclicBarrier(2);
			Future<?> check = threads.submit(() -> { barrier.await(); abandoned.stopAbandonedGames(0); return null; });
			Future<?> manual = threads.submit(() -> { barrier.await(); return v1.stopGameInstance(stop(game)); });
			check.get(10, TimeUnit.SECONDS);
			manual.get(10, TimeUnit.SECONDS);
			assertTrue(v1.gameInstances.isEmpty());
			assertEquals(0, repository.count());
		}
	}

	// Last, as the old code has no startAndWait

	@Test
	void item1_aStartThatTakesTooLongIsGivenUpAndCleanedUp() throws Exception {
		when(transpiler.transpileGame(anyString(), anyBoolean())).thenAnswer(call -> { Thread.sleep(2000); return "var x;"; });
		GameInstanceService game = context.getBean(GameInstanceService.class);
		ReflectionTestUtils.setField(game, "startLimitSeconds", 1L);
		game.setupVariables(games.getGame("game", ""), usernames.getUsername("teacher", ""), false, false);
		assertThrows(IllegalStateException.class, game::startAndWait);
		assertEquals(1, repository.count());
		waitUntil(() -> repository.count() == 0);
		game.join(1000);
		assertFalse(game.isAlive());
	}
}
