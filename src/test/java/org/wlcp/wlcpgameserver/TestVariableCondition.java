package org.wlcp.wlcpgameserver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import javax.script.ScriptEngine;
import javax.script.ScriptEngineManager;
import javax.script.ScriptException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.wlcp.wlcpgameserver.datamodel.master.GameInstance;
import org.wlcp.wlcpgameserver.dto.UsernameDto;
import org.wlcp.wlcpgameserver.dto.messages.DisplayTextMessage;
import org.wlcp.wlcpgameserver.dto.messages.SingleButtonPressMessage;
import org.wlcp.wlcpgameserver.dto.messages.TimerDurationMessage;
import org.wlcp.wlcpgameserver.dto.messages.combined.CombinedMessage;
import org.wlcp.wlcpgameserver.feignclient.dto.StartLoggingGameInstanceDto;
import org.wlcp.wlcpgameserver.model.Player;
import org.wlcp.wlcpgameserver.model.TeamPlayer;
import org.wlcp.wlcpgameserver.model.UsernameClientData;
import org.wlcp.wlcpgameserver.service.MetricsService;
import org.wlcp.wlcpgameserver.service.impl.GameInstanceService;
import org.wlcp.wlcpgameserver.service.impl.PlayerVMService;

/** Runs a script as wlcp-transpiler writes it, with variables in a master VM and a pretend phone. */
@Timeout(20)
class TestVariableCondition {

	/** State 1 waits for the score with a time-out, state 2 for a button with a time-out, and 3 and 4 for a button. */
	private static final String GAME = """
			var states = { START_STATE_0 : 0, OUTPUT_STATE_1 : 1, OUTPUT_STATE_2 : 2, OUTPUT_STATE_3 : 3, OUTPUT_STATE_4 : 4 };
			var FSMGame = {
			   running : true, state : states.OUTPUT_STATE_1, oldState : null, playerVM : null, score : 3, word : "x",
			   start : function() {
			      while(this.running) {
			         if(this.state != -1) { this.oldState = this.state; this.stateMachine(this.state); } else { this.running = false; }
			      }
			   },
			   stateMachine : function(state) { this["OUTPUT_STATE_" + state](); },
			   OUTPUT_STATE_1 : function() {
			      this.playerVM.DisplayText("Collect points!");
			      this.playerVM.Timer(TIME_OUT, states.OUTPUT_STATE_4);
			      this.state = this.playerVM.VariableCondition(["FSMGame.score > 5", "FSMGame.word == \\"go\\""], [states.OUTPUT_STATE_2, states.OUTPUT_STATE_3]);
			   },
			   OUTPUT_STATE_2 : function() { this.playerVM.DisplayText("You win!"); this.playerVM.Timer(1, states.OUTPUT_STATE_3); this.button(states.OUTPUT_STATE_4); },
			   OUTPUT_STATE_3 : function() { this.playerVM.DisplayText("Third"); this.button(-1); },
			   OUTPUT_STATE_4 : function() { this.playerVM.DisplayText("Fourth"); this.button(-1); },
			   button : function(next) { this.state = this.playerVM.SingleButtonPress(["1"], [next], ["", "", "", ""]); }
			};
			""";

	private final PlayerVMService master = new PlayerVMService();
	private final PlayerVMService vm = new PlayerVMService();
	private final List<String> texts = new CopyOnWriteArrayList<>();
	private final List<List<String>> combined = new CopyOnWriteArrayList<>();
	private final List<Integer> countdowns = new CopyOnWriteArrayList<>();

	@BeforeEach
	void setUp() throws Exception {
		GameInstance instance = mock(GameInstance.class);
		when(instance.getGameInstanceId()).thenReturn(7);
		GameInstanceService game = mock(GameInstanceService.class);
		when(game.getGameInstance()).thenReturn(instance);
		when(game.getStartLoggingGameInstanceDto()).thenReturn(new StartLoggingGameInstanceDto("g", "ann", false));
		when(game.getMasterPlayerVMService()).thenReturn(master);
		UsernameDto username = new UsernameDto();
		username.usernameId = "ann";
		SimpMessagingTemplate phone = mock(SimpMessagingTemplate.class);
		doAnswer(call -> {
			Object message = call.getArgument(1);
			if(message instanceof DisplayTextMessage text) {
				texts.add(text.displayText);
			} else if(message instanceof TimerDurationMessage timer) {
				countdowns.add(timer.duration);
			} else if(message instanceof CombinedMessage all) {
				combined.add(all.outputMessages.stream().map(output -> ((DisplayTextMessage) output.msg).displayText).toList());
			}
			return null;
		}).when(phone).convertAndSend(anyString(), any(Object.class));
		ReflectionTestUtils.setField(vm, "messageTemplate", phone);
		ReflectionTestUtils.setField(vm, "metricsService", mock(MetricsService.class));
		ReflectionTestUtils.setField(vm, "gameInstanceService", game);
		ReflectionTestUtils.setField(vm, "player", new Player(new UsernameClientData(username, "s"), new TeamPlayer(0, 1)));
		engine(master, 60);
	}

	private static ScriptEngine engine(PlayerVMService service, int timeOut) throws ScriptException {
		ScriptEngine engine = new ScriptEngineManager().getEngineByName("nashorn");
		engine.eval(GAME.replace("TIME_OUT", "" + timeOut));
		ReflectionTestUtils.setField(service, "scriptEngine", engine);
		return engine;
	}

	/** Plays from state 1 on its own thread, as the game server does. */
	private CompletableFuture<Void> play(int timeOut) throws Exception {
		ScriptEngine engine = engine(vm, timeOut);
		engine.put("vm", vm);
		CompletableFuture<Void> ended = new CompletableFuture<>();
		Thread thread = new Thread(() -> {
			try {
				engine.eval("FSMGame.playerVM = vm; FSMGame.start();");
				ended.complete(null);
			} catch(Throwable t) {
				ended.completeExceptionally(t);
			}
		});
		thread.setDaemon(true);
		thread.start();
		return ended;
	}

	private void waitForScreens(int count) throws InterruptedException {
		while(combined.size() < count) {
			Thread.sleep(5);
		}
		//Long enough for a wait to have started, and for anything sent too often to show
		Thread.sleep(200);
		assertEquals(count, combined.size(), combined::toString);
	}

	private void press() {
		SingleButtonPressMessage press = new SingleButtonPressMessage();
		press.buttonPress = 1;
		vm.unblock(press);
	}

	@Test
	void waitsForAnotherPlayersChange() throws Exception {
		play(60);
		waitForScreens(1);
		assertEquals(List.of("Collect points!"), texts);
		//Sent when the wait starts, not when it ends
		assertEquals(List.of("Collect points!"), combined.get(0));
		assertEquals(List.of(60), countdowns);

		vm.setGlobalVariable("FSMGame.score += 1");
		waitForScreens(1);
		long changed = System.nanoTime();
		vm.setGlobalVariable("FSMGame.score = 6");
		while(texts.size() < 2) {
			Thread.sleep(1);
		}
		//Sooner than the once a second check
		assertTrue(System.nanoTime() - changed < 500_000_000L);
		assertEquals("You win!", texts.get(1));
	}

	@Test
	void aConditionThatAlreadyHoldsGoesStraightOnAndTheFirstWins() throws Exception {
		vm.setGlobalVariable("FSMGame.score = 9; FSMGame.word = 'go'");
		play(60);
		waitForScreens(2);
		assertEquals(List.of("Collect points!", "You win!"), texts);
	}

	@Test
	void seesConditionsThatDependOnTheTime() throws Exception {
		play(60);
		long at = System.currentTimeMillis() + 300;
		assertEquals(5, vm.VariableCondition(new String[] { "Date.now() > " + at }, new int[] { 5 }));
	}

	@Test
	void timesOut() throws Exception {
		play(1);
		waitForScreens(1);
		waitForScreens(2);
		assertEquals(List.of("Collect points!", "Fourth"), texts);
	}

	@Test
	void anOldTimeOutDoesNotAffectLaterStates() throws Exception {
		CompletableFuture<Void> ended = play(60);
		vm.setGlobalVariable("FSMGame.score = 6");
		waitForScreens(2);
		//Answered before state 2's time-out of a second
		press();
		waitForScreens(3);
		Thread.sleep(1200);
		assertEquals(List.of("Collect points!", "You win!", "Fourth"), texts);

		press();
		ended.get(5, TimeUnit.SECONDS);
	}

	@Test
	void reconnectingShowsTheStateAgain() throws Exception {
		play(60);
		waitForScreens(1);
		vm.reconnect();
		waitForScreens(2);
		assertEquals(List.of("Collect points!", "Collect points!"), texts);
		assertEquals(List.of("Collect points!"), combined.get(1));

		vm.setGlobalVariable("FSMGame.word = 'go'");
		waitForScreens(3);
		assertEquals("Third", texts.get(2));
	}

	@Test
	void lateAnswersAreIgnored() throws Exception {
		play(60);
		waitForScreens(1);
		press();
		waitForScreens(1);
		vm.setGlobalVariable("FSMGame.score = 6");
		waitForScreens(2);
	}

	@Test
	void shutdownEndsTheWait() throws Exception {
		CompletableFuture<Void> ended = play(60);
		waitForScreens(1);
		vm.shutdown();
		ended.get(5, TimeUnit.SECONDS);
		assertEquals(1, texts.size());
	}

	@Test
	void aBadExpressionDoesNotLockTheVariables() throws Exception {
		assertThrows(ScriptException.class, () -> vm.setGlobalVariable("FSMGame.score **= 2"));
		assertThrows(ScriptException.class, () -> vm.getGlobalVariable("score +"));
		assertThrows(ScriptException.class, () -> vm.VariableCondition(new String[] { "nope > 1" }, new int[] { 1 }));
		assertEquals(3, ((Number) vm.getGlobalVariable("score")).intValue());
		assertFalse(texts.contains("You win!"));
	}
}
