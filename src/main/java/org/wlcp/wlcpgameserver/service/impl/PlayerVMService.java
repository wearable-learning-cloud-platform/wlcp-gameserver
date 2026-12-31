package org.wlcp.wlcpgameserver.service.impl;

import java.util.Map;
import java.util.Random;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import javax.script.Invocable;
import javax.script.ScriptEngine;
import javax.script.ScriptEngineManager;
import javax.script.ScriptException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Scope;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Controller;
import org.wlcp.wlcpgameserver.dto.messages.DisplayPhotoMessage;
import org.wlcp.wlcpgameserver.dto.messages.DisplayTextMessage;
import org.wlcp.wlcpgameserver.dto.messages.EmptyMessage;
import org.wlcp.wlcpgameserver.dto.messages.IMessage;
import org.wlcp.wlcpgameserver.dto.messages.KeyboardInputMessage;
import org.wlcp.wlcpgameserver.dto.messages.NoStateMessage;
import org.wlcp.wlcpgameserver.dto.messages.PhotoCheckMessage;
import org.wlcp.wlcpgameserver.dto.messages.NoTransitionMessage;
import org.wlcp.wlcpgameserver.dto.messages.PlaySoundMessage;
import org.wlcp.wlcpgameserver.dto.messages.PlayVideoMessage;
import org.wlcp.wlcpgameserver.dto.messages.SequenceButtonPressMessage;
import org.wlcp.wlcpgameserver.dto.messages.SingleButtonPressMessage;
import org.wlcp.wlcpgameserver.dto.messages.TimerDurationMessage;
import org.wlcp.wlcpgameserver.dto.messages.combined.CombinedMessage;
import org.wlcp.wlcpgameserver.dto.messages.combined.InputMessage;
import org.wlcp.wlcpgameserver.dto.messages.combined.MessageType;
import org.wlcp.wlcpgameserver.dto.messages.combined.OutputMessage;
import org.wlcp.wlcpgameserver.feignclient.dto.LogEventGamePlayerCommunicationDto.DataDirection;
import org.wlcp.wlcpgameserver.feignclient.dto.LogEventGamePlayerCommunicationDto.Input;
import org.wlcp.wlcpgameserver.feignclient.dto.LogEventGamePlayerCommunicationDto.Output;
import org.wlcp.wlcpgameserver.feignclient.dto.LogEventGamePlayerServerEventDto.Event;
import org.wlcp.wlcpgameserver.feignclient.dto.LogEventGamePlayerServerEventDto.Type;
import org.wlcp.wlcpgameserver.model.Player;
import org.wlcp.wlcpgameserver.service.MetricsService;

import org.openjdk.nashorn.api.scripting.JSObject;

/**
 * Runs the game script for one player. Only this VM's own thread runs the script and uses its engine,
 * apart from the master VM's engine, which is used under masterGlobalVariableMutex. Other threads only
 * leave messages for it: unblock, reconnect and shutdown.
 */
@Controller
@Scope("prototype")
public class PlayerVMService extends Thread {
	
	Logger logger = LoggerFactory.getLogger(GameInstanceService.class);
	
	@Autowired
	SimpMessagingTemplate messageTemplate;
	
	@Autowired
	private MetricsService metricsService;
	
	private GameInstanceService gameInstanceService;
	private Player player;
	private String transpiledGame;
	private ScriptEngine scriptEngine;
	
	/** Guards the messages other threads leave for the VM. Never held while running script or sending. */
	private final Object lock = new Object();
	/** What the phone was asked for, until it answers. Null when no answer is expected. */
	private IMessage expected = null;
	private IMessage received = null;
	private boolean reconnect = false;
	private boolean shutdown = false;
	private boolean ended = false;
	
	//Only used by the VM's thread
	private boolean loaded = false;
	private IMessage answer = null;
	private boolean timeOutSet = false;
	private long timeOutAt = 0;
	private int timeOutNextState = 0;
	private String[] stateNames = null;
	
	/** Why the master VM couldn't load the game. Read after its thread has ended. */
	private Throwable loadFailure = null;
	
	//What await returns when it doesn't return the next state
	private static final int ANSWERED = Integer.MIN_VALUE;
	private static final int STILL_WAITING = Integer.MIN_VALUE + 1;
	private static final int STOPPED = -3;
	private static final long VARIABLE_POLL_NANOSECONDS = 17_000_000L;
	
	private CombinedMessage combinedMessage = new CombinedMessage();
	private Semaphore masterGlobalVariableMutex = new Semaphore(1);
	/** Only used on the master VM. Goes up whenever a variable may have changed. */
	private volatile int globalVariableChanges = 0;
	private static final long VARIABLE_RECHECK_NANOSECONDS = 1_000_000_000L;
	private final Random random = new Random();
	
	public void setupVariables(GameInstanceService gameInstanceService, Player player, String transpiledGame) {
		this.gameInstanceService = gameInstanceService;
		this.player = player;
		this.transpiledGame = transpiledGame;
		logger.info("PlayerVM for username :" + player.usernameClientData.username.usernameId + " started on game instance: " + gameInstanceService.getGameInstance().getGameInstanceId());
		this.setName("WLCP-" + gameInstanceService.getGame().gameId + "-" + gameInstanceService.getGameInstance().getGameInstanceId() + "-" + player.usernameClientData.username.usernameId + "T" + player.teamPlayer.team + "P" + player.teamPlayer.player);
	}

	@Override
	public void run() {
		if(isMaster()) {
			//Its engine only holds the variables, the script never plays
			try {
				loadGame();
			} catch (Throwable t) {
				loadFailure = t;
			}
			return;
		}
		play();
	}
	
	private boolean isMaster() {
		return player.teamPlayer.team < 0;
	}
	
	/** Waits until the master VM has the variables. */
	public void awaitMaster(long milliseconds) throws InterruptedException {
		join(milliseconds);
		if(isAlive()) {
			throw new IllegalStateException("The master VM took too long to load the game");
		}
		if(loadFailure != null) {
			throw new IllegalStateException("The master VM couldn't load the game", loadFailure);
		}
	}
	
	/** Plays to the end, and again from the last state if the player reconnected meanwhile. */
	private void play() {
		while(true) {
			try {
				if(loaded) {
					prepareLastState();
				} else {
					loadGame();
				}
				stopScriptIfShutdown();
				((Invocable) scriptEngine).invokeMethod(scriptEngine.get("FSMGame"), "start");
			} catch (Throwable t) {
				//The player is told below that the game ended, so their screen doesn't just freeze
				logger.error("The game of " + getName() + " stopped because of an error", t);
			}
			try {
				endOfGame();
			} catch (Throwable t) {
				logger.error("The end of the game of " + getName() + " could not be handled", t);
			}
			synchronized(lock) {
				if(!reconnect || shutdown) {
					ended = true;
					lock.notifyAll();
					return;
				}
				reconnect = false;
			}
		}
	}
	
	private void loadGame() throws ScriptException, NoSuchMethodException {
		scriptEngine = new ScriptEngineManager().getEngineByName("nashorn");
		scriptEngine.eval(transpiledGame);
		scriptEngine.eval("FSMGame.gameInstanceId = " + gameInstanceService.getGameInstance().getGameInstanceId() + ";");
		Invocable invocable = (Invocable) scriptEngine;
		invocable.invokeFunction("SetGameVariables", gameInstanceService.getGameInstance().getGameInstanceId(), player.teamPlayer.team + 1, player.teamPlayer.player + 1, this);
		loaded = true;
	}
	
	/** After the game has ended, for a player who reconnects. */
	private void prepareLastState() throws ScriptException {
		cancelTimer();
		combinedMessage.outputMessages.clear();
		combinedMessage.inputMessages.clear();
		gotoSameState();
		scriptEngine.eval("FSMGame.running = true;");
	}
	
	private void endOfGame() {
		//First, so the player is told even if saving fails
		messageTemplate.convertAndSend("/subscription/gameInstance/" + gameInstanceService.getGameInstance().getGameInstanceId() + "/gameEnded/" + this.player.usernameClientData.username.usernameId + "/" + this.player.teamPlayer.team + "/" + this.player.teamPlayer.player,  "{}");
		gameInstanceService.playerEnded(this.player);
	}
	
	/** Asks the VM to stop. It does so on its own thread, see awaitEnd. */
	public void shutdown() {
		synchronized(lock) {
			shutdown = true;
			lock.notifyAll();
		}
	}
	
	/** Waits for the VM to end. Returns false if it hasn't by the deadline, a System.nanoTime. */
	public boolean awaitEnd(long deadline) throws InterruptedException {
		synchronized(lock) {
			while(!ended) {
				long left = deadline - System.nanoTime();
				if(left <= 0) { return false; }
				TimeUnit.NANOSECONDS.timedWait(lock, left);
			}
			return true;
		}
	}
	
	/** Ends the script's loop after the current state, if the VM was asked to stop. */
	private boolean stopScriptIfShutdown() {
		synchronized(lock) {
			if(!shutdown) { return false; }
		}
		if(scriptEngine != null) {
			try {
				scriptEngine.eval("FSMGame.running = false;");
			} catch (ScriptException e) {
				throw new IllegalStateException("Unable to stop the script", e);
			}
		}
		return true;
	}
	
	/** Call before asking the phone. Answers to anything earlier are dropped. */
	private void expect(IMessage message) {
		synchronized(lock) {
			expected = message;
			received = null;
		}
	}
	
	/** Waits for the phone's answer, a reconnect, the state's time-out or a shutdown. */
	private int await() {
		return await(Long.MAX_VALUE);
	}
	
	/**
	 * Returns ANSWERED with the message in answer, STILL_WAITING if nothing happened in the given time,
	 * or else the next state.
	 */
	private int await(long nanoseconds) {
		long started = System.nanoTime();
		int state;
		synchronized(lock) {
			while(true) {
				if(shutdown) {
					state = STOPPED;
					break;
				}
				if(received != null) {
					answer = received;
					received = null;
					state = ANSWERED;
					break;
				}
				if(reconnect) {
					reconnect = false;
					expected = null;
					state = STILL_WAITING;
					break;
				}
				long now = System.nanoTime();
				if(timeOutSet && timeOutAt - now <= 0) {
					expected = null;
					return timeOutNextState;
				}
				long left = nanoseconds - (now - started);
				if(left <= 0) { return STILL_WAITING; }
				if(timeOutSet) { left = Math.min(left, timeOutAt - now); }
				try {
					TimeUnit.NANOSECONDS.timedWait(lock, left);
				} catch (InterruptedException e) {
					//Nothing interrupts a VM but the server stopping
					shutdown = true;
				}
			}
		}
		if(state == STOPPED) {
			stopScriptIfShutdown();
			return STOPPED;
		}
		logEvent(Type.TRANSITION, Event.EXIT);
		return state == ANSWERED ? ANSWERED : gotoSameState();
	}
	
	/** The phone's answer. Dropped unless the VM is waiting for one of this kind and has none yet. */
	public void unblock(IMessage message) {
		synchronized(lock) {
			if(message != null && expected != null && message.getClass().equals(expected.getClass())) {
				expected = null;
				received = message;
				lock.notifyAll();
			}
		}
	}
	
	/** Shows the current state again, or the last one if the game has ended. */
	public void reconnect() {
		synchronized(lock) {
			if(shutdown) { return; }
			if(!ended) {
				reconnect = true;
				lock.notifyAll();
				return;
			}
			ended = false;
		}
		new Thread(this::play, getName()).start();
	}
	
	/** Reads the script's state here, on the VM's thread, because metrics runs on another. */
	private void logEvent(Type type, Event event) {
		Integer state = null;
		Integer oldState = null;
		boolean running = false;
		String stateName = null;
		if(scriptEngine != null && scriptEngine.get("FSMGame") instanceof JSObject game) {
			state = game.getMember("state") instanceof Number number ? (Integer) number.intValue() : null;
			oldState = game.getMember("oldState") instanceof Number number ? (Integer) number.intValue() : null;
			running = Boolean.TRUE.equals(game.getMember("running"));
			if(stateNames == null && scriptEngine.get("states") instanceof JSObject states) {
				stateNames = states.keySet().toArray(new String[0]);
			}
			if(state != null && stateNames != null && state >= 0 && state < stateNames.length) {
				stateName = stateNames[state];
			}
		}
		if(state == null || oldState == null) { return; }
		metricsService.logServerEvent(gameInstanceService.getStartLoggingGameInstanceDto().id, player, type, event, state, oldState, running, stateName);
	}
	
	public void NoState() {
		stopScriptIfShutdown();
		logEvent(Type.STATE, Event.ENTER);
		NoStateMessage msg = new NoStateMessage();
		messageTemplate.convertAndSend("/subscription/gameInstance/" + gameInstanceService.getGameInstance().getGameInstanceId() + "/noState/" + player.usernameClientData.username.usernameId + "/" + player.teamPlayer.team + "/" + player.teamPlayer.player,  msg);
		combinedMessage.outputMessages.add(new OutputMessage(MessageType.NO_STATE, msg));
		messageTemplate.convertAndSend("/subscription/gameInstance/" + gameInstanceService.getGameInstance().getGameInstanceId() + "/combinedMessage/" + player.usernameClientData.username.usernameId + "/" + player.teamPlayer.team + "/" + player.teamPlayer.player,  combinedMessage);
		combinedMessage.outputMessages.clear();
		combinedMessage.inputMessages.clear();
		metricsService.logServerCommunication(gameInstanceService.getGameInstance().getGameInstanceId(), player.teamPlayer.team, player.teamPlayer.player, DataDirection.SERVER_SEND, Output.NONE, Input.NONE, "No State");
		logEvent(Type.STATE, Event.EXIT);
	}
	
	public void DisplayText(String text) throws ScriptException {
		stopScriptIfShutdown();
		logEvent(Type.STATE, Event.ENTER);
		DisplayTextMessage msg = new DisplayTextMessage();
		msg.displayText = text;
		messageTemplate.convertAndSend("/subscription/gameInstance/" + gameInstanceService.getGameInstance().getGameInstanceId() + "/displayText/" + player.usernameClientData.username.usernameId + "/" + player.teamPlayer.team + "/" + player.teamPlayer.player,  msg);
		combinedMessage.outputMessages.add(new OutputMessage(MessageType.DISPLAY_TEXT, msg));
		metricsService.logServerCommunication(gameInstanceService.getStartLoggingGameInstanceDto().id, player.teamPlayer.team, player.teamPlayer.player, DataDirection.SERVER_SEND, Output.DISPLAY_TEXT, Input.NONE, MetricsService.convertMessage(msg));
		logEvent(Type.STATE, Event.EXIT);
	}
	
	public void DisplayPhoto(String url, int scale) {
		stopScriptIfShutdown();
		logEvent(Type.STATE, Event.ENTER);
		DisplayPhotoMessage msg = new DisplayPhotoMessage();
		msg.url = url;
		msg.scale = scale;
		messageTemplate.convertAndSend("/subscription/gameInstance/" + gameInstanceService.getGameInstance().getGameInstanceId() + "/displayPhoto/" + player.usernameClientData.username.usernameId + "/" + player.teamPlayer.team + "/" + player.teamPlayer.player,  msg);
		combinedMessage.outputMessages.add(new OutputMessage(MessageType.DISPLAY_PHOTO, msg));
		metricsService.logServerCommunication(gameInstanceService.getStartLoggingGameInstanceDto().id, player.teamPlayer.team, player.teamPlayer.player, DataDirection.SERVER_SEND, Output.DISPLAY_PHOTO, Input.NONE, MetricsService.convertMessage(msg));
		logEvent(Type.STATE, Event.EXIT);
	}
	
	public void PlaySound(String url) {
		stopScriptIfShutdown();
		logEvent(Type.STATE, Event.ENTER);
		PlaySoundMessage msg = new PlaySoundMessage();
		msg.url = url;
		messageTemplate.convertAndSend("/subscription/gameInstance/" + gameInstanceService.getGameInstance().getGameInstanceId() + "/playSound/" + player.usernameClientData.username.usernameId + "/" + player.teamPlayer.team + "/" + player.teamPlayer.player,  msg);
		combinedMessage.outputMessages.add(new OutputMessage(MessageType.PLAY_SOUND, msg));
		metricsService.logServerCommunication(gameInstanceService.getStartLoggingGameInstanceDto().id, player.teamPlayer.team, player.teamPlayer.player, DataDirection.SERVER_SEND, Output.PLAY_SOUND, Input.NONE, MetricsService.convertMessage(msg));
		logEvent(Type.STATE, Event.EXIT);
	} 
	
	public void PlayVideo(String url) {
		stopScriptIfShutdown();
		logEvent(Type.STATE, Event.ENTER);
		PlayVideoMessage msg = new PlayVideoMessage();
		msg.url = url;
		messageTemplate.convertAndSend("/subscription/gameInstance/" + gameInstanceService.getGameInstance().getGameInstanceId() + "/playVideo/" + player.usernameClientData.username.usernameId + "/" + player.teamPlayer.team + "/" + player.teamPlayer.player,  msg);
		combinedMessage.outputMessages.add(new OutputMessage(MessageType.PLAY_VIDEO, msg));
		metricsService.logServerCommunication(gameInstanceService.getStartLoggingGameInstanceDto().id, player.teamPlayer.team, player.teamPlayer.player, DataDirection.SERVER_SEND, Output.PLAY_VIDEO, Input.NONE, MetricsService.convertMessage(msg));
		logEvent(Type.STATE, Event.EXIT);
	}
		
	
	public void NoTransition() {
		logEvent(Type.TRANSITION, Event.ENTER);
		NoTransitionMessage msg = new NoTransitionMessage();
		messageTemplate.convertAndSend("/subscription/gameInstance/" + gameInstanceService.getGameInstance().getGameInstanceId() + "/noTransition/" + player.usernameClientData.username.usernameId + "/" + player.teamPlayer.team + "/" + player.teamPlayer.player,  msg);
		combinedMessage.inputMessages.add(new InputMessage(MessageType.NO_TRANSITION, msg));
		messageTemplate.convertAndSend("/subscription/gameInstance/" + gameInstanceService.getGameInstance().getGameInstanceId() + "/combinedMessage/" + player.usernameClientData.username.usernameId + "/" + player.teamPlayer.team + "/" + player.teamPlayer.player,  combinedMessage);
		combinedMessage.outputMessages.clear();
		combinedMessage.inputMessages.clear();
		try {
			metricsService.logServerCommunication(gameInstanceService.getStartLoggingGameInstanceDto().id, player.teamPlayer.team, player.teamPlayer.player, DataDirection.SERVER_SEND, Output.NONE, Input.NONE, "No Transition");
			logEvent(Type.TRANSITION, Event.EXIT);
		} catch (Exception e) {
			
		}
	}

	public int SingleButtonPress(String[] buttons, int[] transitions, String[] labels) {
		while(true) {
			SingleButtonPressMessage msg = new SingleButtonPressMessage();
			msg.label1 = labels[0];
			msg.label2 = labels[1];
			msg.label3 = labels[2];
			msg.label4 = labels[3];
			expect(msg);
			messageTemplate.convertAndSend("/subscription/gameInstance/" + gameInstanceService.getGameInstance().getGameInstanceId() + "/singleButtonPressRequest/" + player.usernameClientData.username.usernameId + "/" + player.teamPlayer.team + "/" + player.teamPlayer.player,  msg);
			combinedMessage.inputMessages.add(new InputMessage(MessageType.SINGLE_BUTTON_PRESS, msg));
			messageTemplate.convertAndSend("/subscription/gameInstance/" + gameInstanceService.getGameInstance().getGameInstanceId() + "/combinedMessage/" + player.usernameClientData.username.usernameId + "/" + player.teamPlayer.team + "/" + player.teamPlayer.player,  combinedMessage);
			combinedMessage.outputMessages.clear();
			combinedMessage.inputMessages.clear();
			metricsService.logServerCommunication(gameInstanceService.getStartLoggingGameInstanceDto().id, player.teamPlayer.team, player.teamPlayer.player, DataDirection.SERVER_SEND, Output.NONE, Input.SINGLE_BUTTON_PRESS, MetricsService.convertMessage(msg));
			logEvent(Type.TRANSITION, Event.ENTER);
			int state = await();
			if(state != ANSWERED) { return leaveState(state); }
			msg = (SingleButtonPressMessage) answer;
			for(int i = 0; i < buttons.length; i++) {
				if(buttons[i].equals(Integer.toString(msg.buttonPress))) {
					return leaveState(transitions[i]);
				}
			}
		}
	}
	
	public int SequenceButtonPress(String[] buttons, int[] transitions) {
		while(true) {
			SequenceButtonPressMessage msg = new SequenceButtonPressMessage();
			expect(msg);
			messageTemplate.convertAndSend("/subscription/gameInstance/" + gameInstanceService.getGameInstance().getGameInstanceId() + "/sequenceButtonPressRequest/" + player.usernameClientData.username.usernameId + "/" + player.teamPlayer.team + "/" + player.teamPlayer.player,  msg);
			combinedMessage.inputMessages.add(new InputMessage(MessageType.SEQUENCE_BUTTON_PRESS, msg));
			messageTemplate.convertAndSend("/subscription/gameInstance/" + gameInstanceService.getGameInstance().getGameInstanceId() + "/combinedMessage/" + player.usernameClientData.username.usernameId + "/" + player.teamPlayer.team + "/" + player.teamPlayer.player,  combinedMessage);
			combinedMessage.outputMessages.clear();
			combinedMessage.inputMessages.clear();
			metricsService.logServerCommunication(gameInstanceService.getStartLoggingGameInstanceDto().id, player.teamPlayer.team, player.teamPlayer.player, DataDirection.SERVER_SEND, Output.NONE, Input.SEQUENCE_BUTTON_PRESS, MetricsService.convertMessage(msg));
			logEvent(Type.TRANSITION, Event.ENTER);
			int state = await();
			if(state != ANSWERED) { return leaveState(state); }
			msg = (SequenceButtonPressMessage) answer;
			for(int i = 0; i < buttons.length; i++) {
				if(buttons[i].equals(msg.sequenceButtonPress)) {
					return leaveState(transitions[i]);
				}
			}
			for(int i = 0; i < buttons.length; i++) {
				if(buttons[i].equals("")) {
					return leaveState(transitions[i]);
				}
			}
		}
	}
	
	public int KeyboardInput(String[] keyboardInput, int[] transitions) {
		while(true) {
			KeyboardInputMessage msg = new KeyboardInputMessage();
			expect(msg);
			messageTemplate.convertAndSend("/subscription/gameInstance/" + gameInstanceService.getGameInstance().getGameInstanceId() + "/keyboardInputRequest/" + player.usernameClientData.username.usernameId + "/" + player.teamPlayer.team + "/" + player.teamPlayer.player,  msg);
			combinedMessage.inputMessages.add(new InputMessage(MessageType.KEYBOARD_INPUT, msg));
			messageTemplate.convertAndSend("/subscription/gameInstance/" + gameInstanceService.getGameInstance().getGameInstanceId() + "/combinedMessage/" + player.usernameClientData.username.usernameId + "/" + player.teamPlayer.team + "/" + player.teamPlayer.player,  combinedMessage);
			combinedMessage.outputMessages.clear();
			combinedMessage.inputMessages.clear();
			metricsService.logServerCommunication(gameInstanceService.getStartLoggingGameInstanceDto().id, player.teamPlayer.team, player.teamPlayer.player, DataDirection.SERVER_SEND, Output.NONE, Input.KEYBOARD_INPUT, MetricsService.convertMessage(msg));
			logEvent(Type.TRANSITION, Event.ENTER);
			int state = await();
			if(state != ANSWERED) { return leaveState(state); }
			msg = (KeyboardInputMessage) answer;
			for(int i = 0; i < keyboardInput.length; i++) {
				if(keyboardInput[i].equals(msg.keyboardInput)) {
					return leaveState(transitions[i]);
				}
			}
			for(int i = 0; i < keyboardInput.length; i++) {
				if(keyboardInput[i].equals("")) {
					return leaveState(transitions[i]);
				}
			}
		}
	}
	
	/**
	 * Photo check transition. Asks the phone to take a photo and score it with the Teachable Machine
	 * model at modelUrl, then picks the next state from the scores. Mirrors KeyboardInput: send the
	 * request, block until the phone replies with a PhotoCheckMessage, compare, return a state.
	 *
	 * targetClasses[i] with thresholds[i] selects transitions[i] when scores[class] >= threshold
	 * (class names compared ignoring case). An empty targetClass is the "anything else" branch. If
	 * nothing matches the request is sent again, like KeyboardInput. A reply that carries an error
	 * says nothing about the photo, so it never takes a branch: the request is sent again and the
	 * player stays on this check.
	 */
	public int PhotoCheck(String modelUrl, String[] targetClasses, double[] thresholds, int[] transitions) {
		boolean retry = false;
		while(true) {
			PhotoCheckMessage msg = new PhotoCheckMessage();
			msg.modelUrl = modelUrl;
			msg.targetClasses = targetClasses;
			msg.thresholds = thresholds;
			msg.retry = retry;
			expect(msg);
			messageTemplate.convertAndSend("/subscription/gameInstance/" + gameInstanceService.getGameInstance().getGameInstanceId() + "/photoCheckRequest/" + player.usernameClientData.username.usernameId + "/" + player.teamPlayer.team + "/" + player.teamPlayer.player,  msg);
			combinedMessage.inputMessages.add(new InputMessage(MessageType.PHOTO_CHECK, msg));
			messageTemplate.convertAndSend("/subscription/gameInstance/" + gameInstanceService.getGameInstance().getGameInstanceId() + "/combinedMessage/" + player.usernameClientData.username.usernameId + "/" + player.teamPlayer.team + "/" + player.teamPlayer.player,  combinedMessage);
			combinedMessage.outputMessages.clear();
			combinedMessage.inputMessages.clear();
			metricsService.logServerCommunication(gameInstanceService.getStartLoggingGameInstanceDto().id, player.teamPlayer.team, player.teamPlayer.player, DataDirection.SERVER_SEND, Output.NONE, Input.PHOTO_CHECK, MetricsService.convertMessage(msg));
			logEvent(Type.TRANSITION, Event.ENTER);
			int state = await();
			if(state != ANSWERED) { return leaveState(state); }
			msg = (PhotoCheckMessage) answer;
			if(msg.error != null || msg.scores == null) {
				logger.info("PhotoCheck for " + player.usernameClientData.username.usernameId + " failed on the phone: " + msg.error);
				retry = false;
				continue;
			}
			for(int i = 0; i < targetClasses.length; i++) {
				if(targetClasses[i] == null || targetClasses[i].isEmpty()) { continue; }
				for(Map.Entry<String, Double> score : msg.scores.entrySet()) {
					if(score.getKey() != null && score.getKey().equalsIgnoreCase(targetClasses[i]) && score.getValue() != null && score.getValue() >= thresholds[i]) {
						logger.info("PhotoCheck for " + player.usernameClientData.username.usernameId + " matched " + score.getKey() + " at " + score.getValue() + " (threshold " + thresholds[i] + ")");
						return leaveState(transitions[i]);
					}
				}
			}
			logger.info("PhotoCheck for " + player.usernameClientData.username.usernameId + " matched nothing. Scores: " + msg.scores);
			for(int i = 0; i < targetClasses.length; i++) {
				if(targetClasses[i] != null && targetClasses[i].isEmpty()) {
					return leaveState(transitions[i]);
				}
			}
			retry = true;
		}
	}

	public int RandomTransition(int[] randomStates) {
		return RandomTransition(randomStates, null);
	}

	/**
	 * Picks one of randomStates using the given probabilities (same order).
	 * Falls back to a uniform pick when probabilities is missing or invalid.
	 */
	public int RandomTransition(int[] randomStates, double[] probabilities) {
		while(true) {
			EmptyMessage msg = new EmptyMessage();
			expect(msg);
			messageTemplate.convertAndSend("/subscription/gameInstance/" + gameInstanceService.getGameInstance().getGameInstanceId() + "/randomInputRequest/" + player.usernameClientData.username.usernameId + "/" + player.teamPlayer.team + "/" + player.teamPlayer.player,  msg);
			combinedMessage.inputMessages.add(new InputMessage(MessageType.RANDOM, msg));
			messageTemplate.convertAndSend("/subscription/gameInstance/" + gameInstanceService.getGameInstance().getGameInstanceId() + "/combinedMessage/" + player.usernameClientData.username.usernameId + "/" + player.teamPlayer.team + "/" + player.teamPlayer.player,  combinedMessage);
			combinedMessage.outputMessages.clear();
			combinedMessage.inputMessages.clear();
			metricsService.logServerCommunication(gameInstanceService.getStartLoggingGameInstanceDto().id, player.teamPlayer.team, player.teamPlayer.player, DataDirection.SERVER_SEND, Output.NONE, Input.RANDOM, MetricsService.convertMessage(msg));
			logEvent(Type.TRANSITION, Event.ENTER);
			int state = await();
			if(state != ANSWERED) { return leaveState(state); }
			msg = (EmptyMessage) answer;
			return leaveState(randomStates[pickWeightedIndex(randomStates.length, probabilities)]);
		}
	}

	private int pickWeightedIndex(int count, double[] probabilities) {
		if(probabilities == null || probabilities.length != count) {
			return random.nextInt(count);
		}
		double sum = 0;
		for(double p : probabilities) {
			if(Double.isNaN(p) || p < 0) { return random.nextInt(count); }
			sum += p;
		}
		if(sum <= 0) { return random.nextInt(count); }
		double r = random.nextDouble() * sum;
		double cumulative = 0;
		for(int i = 0; i < count; i++) {
			cumulative += probabilities[i];
			if(r < cumulative) { return i; }
		}
		//Floating point edge case: return the last transition with a non-zero probability
		for(int i = count - 1; i >= 0; i--) {
			if(probabilities[i] > 0) { return i; }
		}
		return random.nextInt(count);
	}
	
	/**
	 * Waits until one of the conditions is true and returns its state. The first match wins. Conditions
	 * are JavaScript, run on the master VM, where the variables are. They are checked when a variable
	 * changes, and once a second for conditions that depend on something else, such as the time.
	 */
	public int VariableCondition(String[] conditions, int[] transitions) throws ScriptException, InterruptedException {
		expect(null);
		//The phone has nothing to answer, but it needs the state's outputs
		messageTemplate.convertAndSend("/subscription/gameInstance/" + gameInstanceService.getGameInstance().getGameInstanceId() + "/combinedMessage/" + player.usernameClientData.username.usernameId + "/" + player.teamPlayer.team + "/" + player.teamPlayer.player,  combinedMessage);
		combinedMessage.outputMessages.clear();
		combinedMessage.inputMessages.clear();
		logEvent(Type.TRANSITION, Event.ENTER);
		PlayerVMService master = gameInstanceService.getMasterPlayerVMService();
		boolean checked = false;
		int checkedChanges = 0;
		long checkedAt = 0;
		while(true) {
			//Before checking, as states that wait for nothing can go round for ever
			if(stopScriptIfShutdown()) { return leaveState(STOPPED); }
			//Read before checking, so a change during the check isn't missed
			int changes = master.globalVariableChanges;
			if(!checked || changes != checkedChanges || System.nanoTime() - checkedAt >= VARIABLE_RECHECK_NANOSECONDS) {
				checked = true;
				checkedChanges = changes;
				checkedAt = System.nanoTime();
				for(int i = 0; i < conditions.length; i++) {
					if(master.isTrueMaster(conditions[i])) {
						logEvent(Type.TRANSITION, Event.EXIT);
						return leaveState(transitions[i]);
					}
				}
			}
			int state = await(VARIABLE_POLL_NANOSECONDS);
			if(state != STILL_WAITING) { return leaveState(state); }
		}
	}
	
	public void Delay(int delay) throws InterruptedException {
		expect(null);
		TimerDurationMessage msg = new TimerDurationMessage();
		msg.duration = delay;
		messageTemplate.convertAndSend("/subscription/gameInstance/" + gameInstanceService.getGameInstance().getGameInstanceId() + "/timerDurationRequest/" + player.usernameClientData.username.usernameId + "/" + player.teamPlayer.team + "/" + player.teamPlayer.player,  msg);
		combinedMessage.inputMessages.add(new InputMessage(MessageType.TIMER_DURATION, msg));
		messageTemplate.convertAndSend("/subscription/gameInstance/" + gameInstanceService.getGameInstance().getGameInstanceId() + "/combinedMessage/" + player.usernameClientData.username.usernameId + "/" + player.teamPlayer.team + "/" + player.teamPlayer.player,  combinedMessage);
		combinedMessage.outputMessages.clear();
		combinedMessage.inputMessages.clear();
		metricsService.logServerCommunication(gameInstanceService.getStartLoggingGameInstanceDto().id, player.teamPlayer.team, player.teamPlayer.player, DataDirection.SERVER_SEND, Output.NONE, Input.TIMER, MetricsService.convertMessage(msg));
		logEvent(Type.TRANSITION, Event.ENTER);
		long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(delay);
		synchronized(lock) {
			long left;
			while(!shutdown && (left = until - System.nanoTime()) > 0) {
				TimeUnit.NANOSECONDS.timedWait(lock, left);
			}
		}
		stopScriptIfShutdown();
	}
	
	public void Timer(int delay, int nextState) {
		TimerDurationMessage msg = new TimerDurationMessage();
		msg.duration = delay;
		msg.isTimer = true;
		messageTemplate.convertAndSend("/subscription/gameInstance/" + gameInstanceService.getGameInstance().getGameInstanceId() + "/timerDurationRequest/" + player.usernameClientData.username.usernameId + "/" + player.teamPlayer.team + "/" + player.teamPlayer.player,  msg);
		combinedMessage.inputMessages.add(new InputMessage(MessageType.TIMER_DURATION, msg));
		startTimer(delay, nextState);
		metricsService.logServerCommunication(gameInstanceService.getStartLoggingGameInstanceDto().id, player.teamPlayer.team, player.teamPlayer.player, DataDirection.SERVER_SEND, Output.NONE, Input.TIMER, MetricsService.convertMessage(msg));
		logEvent(Type.TRANSITION, Event.ENTER);
	}
	
	private void startTimer(int delay, int nextState) {
		timeOutAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(delay);
		timeOutNextState = nextState;
		timeOutSet = true;
	}
	
	private void cancelTimer() {
		timeOutSet = false;
	}
	
	/** Every wait ends here, so that a time-out only applies to the state that set it. */
	private int leaveState(int nextState) {
		cancelTimer();
		return nextState;
	}
	
	/** Whether a condition holds. It may be any value JavaScript takes as true. */
	private boolean isTrueMaster(String condition) throws ScriptException, InterruptedException {
		masterGlobalVariableMutex.acquire();
		try {
			return Boolean.TRUE.equals(scriptEngine.eval("!!(" + condition + "\n)"));
		} finally {
			masterGlobalVariableMutex.release();
		}
	}
	
	public Object getGlobalVariableMaster(String variableName) throws ScriptException, InterruptedException {
		masterGlobalVariableMutex.acquire();
		try {
			return scriptEngine.eval("FSMGame." + variableName);
		} finally {
			masterGlobalVariableMutex.release();
		}
	}

	public Object getGlobalVariable(String variableName) throws ScriptException, InterruptedException {
		stopScriptIfShutdown();
		return gameInstanceService.getMasterPlayerVMService().getGlobalVariableMaster(variableName);
	}

	public Object setGlobalVariableMaster(String expression) throws ScriptException, InterruptedException {
		masterGlobalVariableMutex.acquire();
		try {
			return scriptEngine.eval(expression);
		} finally {
			globalVariableChanges++;
			masterGlobalVariableMutex.release();
		}
	}

	public Object setGlobalVariable(String expression) throws ScriptException, InterruptedException {
		stopScriptIfShutdown();
		return gameInstanceService.getMasterPlayerVMService().setGlobalVariableMaster(expression);
	}

	private int gotoSameState() {
		try {
			scriptEngine.eval("FSMGame.state = FSMGame.oldState");

			Object state = scriptEngine.eval("FSMGame.state");

			if (state instanceof Number) {
				return ((Number) state).intValue();
			}

			throw new IllegalStateException(
				"FSMGame.state is not a number: " + state
			);
		} catch (ScriptException e) {
			throw new RuntimeException("Unable to get FSMGame.state", e);
		}
	}
}
