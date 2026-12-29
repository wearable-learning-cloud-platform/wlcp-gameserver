package org.wlcp.wlcpgameserver;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;

import javax.script.ScriptEngine;
import javax.script.ScriptEngineManager;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.wlcp.wlcpgameserver.datamodel.master.GameInstance;
import org.wlcp.wlcpgameserver.dto.UsernameDto;
import org.wlcp.wlcpgameserver.dto.messages.PhotoCheckMessage;
import org.wlcp.wlcpgameserver.feignclient.dto.StartLoggingGameInstanceDto;
import org.wlcp.wlcpgameserver.model.Player;
import org.wlcp.wlcpgameserver.model.TeamPlayer;
import org.wlcp.wlcpgameserver.model.UsernameClientData;
import org.wlcp.wlcpgameserver.service.MetricsService;
import org.wlcp.wlcpgameserver.service.impl.GameInstanceService;
import org.wlcp.wlcpgameserver.service.impl.PlayerVMService;

/** Runs a photo check with a pretend phone that answers each request at once. */
@Timeout(10)
class TestPhotoCheck {

	private final PlayerVMService vm = new PlayerVMService();
	private final List<PhotoCheckMessage> requests = new ArrayList<>();
	private final Queue<PhotoCheckMessage> replies = new ArrayDeque<>();

	@BeforeEach
	void setUp() {
		GameInstance instance = mock(GameInstance.class);
		when(instance.getGameInstanceId()).thenReturn(7);
		GameInstanceService game = mock(GameInstanceService.class);
		when(game.getGameInstance()).thenReturn(instance);
		when(game.getStartLoggingGameInstanceDto()).thenReturn(new StartLoggingGameInstanceDto("g", "ann", false));
		UsernameDto username = new UsernameDto();
		username.usernameId = "ann";
		SimpMessagingTemplate phone = mock(SimpMessagingTemplate.class);
		doAnswer(call -> {
			requests.add(call.getArgument(1));
			vm.unblock(replies.remove());
			return null;
		}).when(phone).convertAndSend(contains("/photoCheckRequest/ann/0/1"), any(Object.class));
		ReflectionTestUtils.setField(vm, "messageTemplate", phone);
		ReflectionTestUtils.setField(vm, "metricsService", mock(MetricsService.class));
		ReflectionTestUtils.setField(vm, "gameInstanceService", game);
		ReflectionTestUtils.setField(vm, "player", new Player(new UsernameClientData(username, "s"), new TeamPlayer(0, 1)));
	}

	private void reply(Map<String, Double> scores, String error) {
		PhotoCheckMessage reply = new PhotoCheckMessage();
		reply.scores = scores;
		reply.error = error;
		replies.add(reply);
	}

	/** Calls it from a script, as the transpiled game does. */
	private int run(String rule) throws Exception {
		ScriptEngine engine = new ScriptEngineManager().getEngineByName("nashorn");
		engine.put("vm", vm);
		return ((Number) engine.eval("vm.PhotoCheck(\"https://m/a/\", " + rule + ")")).intValue();
	}

	private static final String TRIANGLE_OR_OTHER = "[\"\", \"Triangle\"], [0.0, 0.8], [3, 2]";
	private static final String TRIANGLE_ONLY = "[\"Triangle\"], [0.8], [2]";

	@Test
	void aMatchWinsOverAnyOtherPhoto() throws Exception {
		reply(Map.of("triangle", 0.8, "Circle", 0.2), null);
		assertEquals(2, run(TRIANGLE_OR_OTHER));
		assertEquals("https://m/a/", requests.get(0).modelUrl);
		assertArrayEquals(new String[] { "", "Triangle" }, requests.get(0).targetClasses);
		assertArrayEquals(new double[] { 0, 0.8 }, requests.get(0).thresholds);
	}

	@Test
	void noMatchGoesToAnyOtherPhoto() throws Exception {
		reply(Map.of("Triangle", 0.79, "Circle", 0.21), null);
		assertEquals(3, run(TRIANGLE_OR_OTHER));
	}

	@Test
	void noMatchAsksAgainWithoutAnyOtherPhoto() throws Exception {
		reply(Map.of("Triangle", 0.1), null);
		reply(Map.of("Triangle", 0.9), null);
		assertEquals(2, run(TRIANGLE_ONLY));
		assertEquals(List.of(false, true), requests.stream().map(request -> request.retry).toList());
	}

	@Test
	void anErrorNeverTakesABranch() throws Exception {
		reply(null, "PREDICT_FAILED");
		reply(Map.of("Triangle", 0.9), null);
		assertEquals(2, run(TRIANGLE_OR_OTHER));
		assertEquals(List.of(false, false), requests.stream().map(request -> request.retry).toList());
	}
}
