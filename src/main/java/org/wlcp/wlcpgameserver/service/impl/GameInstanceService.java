package org.wlcp.wlcpgameserver.service.impl;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Scope;
import org.springframework.messaging.handler.annotation.DestinationVariable;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.simp.SimpAttributesContextHolder;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.wlcp.wlcpgameserver.controller.GameInstanceController;
import org.wlcp.wlcpgameserver.datamodel.enums.ConnectionStatus;
import org.wlcp.wlcpgameserver.datamodel.enums.GameStatus;
import org.wlcp.wlcpgameserver.datamodel.master.GameInstance;
import org.wlcp.wlcpgameserver.datamodel.master.GameInstancePlayer;
import org.wlcp.wlcpgameserver.dto.EditorGameDto;
import org.wlcp.wlcpgameserver.dto.GameDto;
import org.wlcp.wlcpgameserver.dto.UsernameDto;
import org.wlcp.wlcpgameserver.dto.messages.ConnectRequestMessage;
import org.wlcp.wlcpgameserver.dto.messages.ConnectResponseMessage;
import org.wlcp.wlcpgameserver.dto.messages.ConnectResponseMessage.Code;
import org.wlcp.wlcpgameserver.dto.messages.EmptyMessage;
import org.wlcp.wlcpgameserver.dto.messages.IMessage;
import org.wlcp.wlcpgameserver.dto.messages.KeyboardInputMessage;
import org.wlcp.wlcpgameserver.dto.messages.PhotoCheckMessage;
import org.wlcp.wlcpgameserver.dto.messages.PlayerAvaliableMessage;
import org.wlcp.wlcpgameserver.dto.messages.SequenceButtonPressMessage;
import org.wlcp.wlcpgameserver.dto.messages.SingleButtonPressMessage;
import org.wlcp.wlcpgameserver.feignclient.TranspilerFeignClient;
import org.wlcp.wlcpgameserver.feignclient.UsernameFeignClient;
import org.wlcp.wlcpgameserver.feignclient.dto.LogEventGamePlayerCommunicationDto.DataDirection;
import org.wlcp.wlcpgameserver.feignclient.dto.LogEventGamePlayerCommunicationDto.Input;
import org.wlcp.wlcpgameserver.feignclient.dto.LogEventGamePlayerCommunicationDto.Output;
import org.wlcp.wlcpgameserver.feignclient.dto.LogEventGamePlayerServerMessageDto.LogEventGamePlayerServerType;
import org.wlcp.wlcpgameserver.feignclient.dto.StartLoggingGameInstanceDto;
import org.wlcp.wlcpgameserver.model.Player;
import org.wlcp.wlcpgameserver.model.TeamPlayer;
import org.wlcp.wlcpgameserver.model.UsernameClientData;
import org.wlcp.wlcpgameserver.repository.GameInstanceRepository;
import org.wlcp.wlcpgameserver.service.MetricsService;

@Controller
@RequestMapping("/controllers")
@Scope("prototype")
public class GameInstanceService extends Thread {
	
	Logger logger = LoggerFactory.getLogger(GameInstanceService.class);
	
	@Autowired
	private GameInstanceRepository gameInstanceRepository;
	
	@Autowired
	private UsernameFeignClient usernameFeignClient;
	
	@Autowired
	private TranspilerFeignClient transpilerFeignClient;
	
	@Autowired
	private MetricsService metricsService;
	
	@Autowired
	private GameInstanceController gameInstanceController;
	
	@Autowired
	private ApplicationContext context;
	
	@Value("${security.jwt-token}")
	private String jwtToken;
	
	private GameDto game;
	private UsernameDto username;
	private volatile GameInstance gameInstance;
	private boolean debugInstance;
	private boolean archivedGame;
	private boolean editorGame;
	private StartLoggingGameInstanceDto startLoggingGameInstanceDto;
	
	private String transpiledGame;
	
	private CopyOnWriteArrayList<IMessage> messages = new CopyOnWriteArrayList<IMessage>();
	private CopyOnWriteArrayList<Player> players = new CopyOnWriteArrayList<Player>();
	
	private volatile boolean running = true;
	
	private PlayerVMService masterPlayerVMService;
	
	/** Counted down when the start has succeeded or failed. */
	public CountDownLatch done = new CountDownLatch(1);
	private volatile Throwable startFailure = null;
	/** Longer than the 60 seconds that the transpiler and metrics can each take to answer. */
	private long startLimitSeconds = 150;
	private long masterLimitMilliseconds = 30_000;
	private long stopLimitSeconds = 5;
	
	/**
	 * Guards who is in the game, and gameInstance's players and saving. Don't wait for a VM or call
	 * another service while holding it: VMs need it to end.
	 */
	private final Object lock = new Object();
	/** Set when the game is stopping. No one can join, and only shutdown changes the database row. */
	private boolean closed = false;
	/** Held for a whole shutdown, so that a second one waits for the first. */
	private final Object stopLock = new Object();
	private boolean stopped = false;
	
	private Timer shutdownTimer = null;
	private long shutdownDelay = 300000; //5 minutes * 60 seconds * 1000 miliseconds
	private TimerTask shutdownTimerTask = null;
	
	public void setupVariables(GameDto game, UsernameDto username, boolean debugInstance, boolean archivedGame) {
		this.game = game;
		this.username = username;
		this.debugInstance = debugInstance;
		this.archivedGame = archivedGame;
	}
	
	/** For a game from the new editor, which the caller has already transpiled. */
	public void setupVariables(EditorGameDto editorGame, String transpiledGame, UsernameDto username, boolean debugInstance) {
		GameDto game = new GameDto();
		game.gameId = editorGame.id;
		game.teamCount = editorGame.teamCount;
		game.playersPerTeam = editorGame.playerCount;
		setupVariables(game, username, debugInstance, false);
		this.transpiledGame = transpiledGame;
		this.editorGame = true;
	}
	
	/** Whether the game is from the new editor. */
	public boolean isEditorGame() {
		return editorGame;
	}
	
	/**
	 * Starts the instance and waits until it can be played. If this throws, the game didn't start and
	 * nothing is left running. Only add the instance to the list of running ones afterwards.
	 */
	public void startAndWait() throws InterruptedException {
		start();
		boolean finished = false;
		try {
			finished = done.await(startLimitSeconds, TimeUnit.SECONDS);
		} finally {
			if(!finished) {
				synchronized(lock) {
					//If it still finishes, it cleans up after itself
					if(done.getCount() > 0) { closed = true; }
				}
			}
		}
		if(done.getCount() > 0) {
			throw new IllegalStateException("The game " + game.gameId + " took too long to start");
		}
		if(startFailure != null) {
			throw new IllegalStateException("The game " + game.gameId + " could not be started", startFailure);
		}
	}
	
	@Override
	public void run() {
		try {
			setup();
			synchronized(lock) {
				if(closed) { throw new IllegalStateException("The start took too long and was given up"); }
				done.countDown();
			}
		} catch (Throwable t) {
			logger.error("The game " + game.gameId + " could not be started", t);
			discardFailedStart();
			startFailure = t;
			done.countDown();
			return;
		}
		while(running) {
			for(IMessage message : messages) {
				handleMessage(message);
			}
			try {
				Thread.sleep(17);
			} catch (InterruptedException e) {
				e.printStackTrace();
			}
		}
	}
	
	private void discardFailedStart() {
		running = false;
		try {
			if(gameInstance != null && gameInstance.getGameInstanceId() != null) { gameInstanceRepository.delete(gameInstance); }
		} catch (RuntimeException e) {
			logger.error("Game Instance: " + gameInstance.getGameInstanceId() + " didn't start, but is still in the database", e);
		}
		if(startLoggingGameInstanceDto != null) { metricsService.stopLoggingGameInstance(startLoggingGameInstanceDto.id); }
	}
	
	private void handleMessage(IMessage message) {

	}
	
	private void setup() throws InterruptedException {
		gameInstance = new GameInstance(game.gameId, username.usernameId, debugInstance);
		gameInstance = gameInstanceRepository.save(gameInstance);
		if(!debugInstance) { logger.info("Game Instance: " + gameInstance.getGameInstanceId() + " started! Playing the game: " + game.gameId); }
		if(debugInstance) { logger.info("Debug Game Instance: " + gameInstance.getGameInstanceId() + " started! Playing the game: " + game.gameId); }
		this.setName("WLCP-" + game.gameId + "-" + gameInstance.getGameInstanceId());
		if(transpiledGame == null) { transpiledGame = transpilerFeignClient.transpileGame(game.gameId, archivedGame); }
		startLoggingGameInstanceDto = metricsService.startLoggingGameInstance(gameInstance.getGameId(), username.usernameId, debugInstance);
		if(startLoggingGameInstanceDto == null) {
			//Metrics is down. Without an id nothing is logged, but the game can be played
			logger.warn("Game Instance: " + gameInstance.getGameInstanceId() + " is not logged, because metrics didn't answer");
			startLoggingGameInstanceDto = new StartLoggingGameInstanceDto(gameInstance.getGameId(), username.usernameId, debugInstance);
		}
		metricsService.logServerMessage(startLoggingGameInstanceDto.id, LogEventGamePlayerServerType.GAME_INSTANCE_STARTED, "Game Instance: " + gameInstance.getGameInstanceId() + " started! Playing the game: " + game.gameId);
		masterPlayerVMService = this.StartMasterVM();
		masterPlayerVMService.awaitMaster(masterLimitMilliseconds);
		//setupShutdownTimer();
	}
	
	private void setupShutdownTimer() {
		shutdownTimer = new Timer("ShutdownTimer-" + gameInstance.getGameId() + "-" + gameInstance.getGameInstanceId());
		shutdownTimerTask = new TimerTask() {
	        public void run() {
	        	for(GameInstancePlayer player : gameInstance.getPlayers()) {
	    			if(player.getWebSocketConnectionStatus().equals(ConnectionStatus.CONNECTED)) {
	    				logger.info("Shutdown Timer has elapsed. Players are still connected. Game instance will continue to run.");
	    				return;
	    			}
	    		}
	        	logger.info("Shutdown Timer has elapsed. No players are connected. Game instance will shutdown.");
	        	shutdownTimer.cancel();
	    		shutdown();
	        }
	    };
		shutdownTimer.schedule(shutdownTimerTask, shutdownDelay, shutdownDelay);
	}
	
	public ConnectResponseMessage userConnect(ConnectRequestMessage connect) {
		
		//Get the user from the db
		UsernameDto usernameDto = usernameFeignClient.getUsername(connect.usernameId, jwtToken);
		
		if(usernameDto == null) {
			usernameDto = new UsernameDto();
			usernameDto.usernameId = connect.usernameId;
			usernameDto.tempPlayer = true;
		}
		
		synchronized(lock) {
			return userConnect(connect, usernameDto);
		}
	}
	
	/** Call with the lock, so that a place that is free stays free until it is taken. */
	private ConnectResponseMessage userConnect(ConnectRequestMessage connect, UsernameDto usernameDto) {
		
		if(closed) {
			ConnectResponseMessage msg = new ConnectResponseMessage();
			msg.code = Code.FAIL;
			return msg;
		}
		
		//Check to make sure the player doesnt already exist in the game (for reconnect)
		if(!debugInstance) {
			for(Player player : players) {
				if(player.usernameClientData.username.usernameId.equals(usernameDto.usernameId)) {
					for(GameInstancePlayer gameInstancePlayer : gameInstance.getPlayers()) {
						if(gameInstancePlayer.getUsernameId().equals(player.usernameClientData.username.usernameId)) {
							gameInstancePlayer.setSessionId(SimpAttributesContextHolder.currentAttributes().getSessionId());
							gameInstancePlayer.setWebSocketConnectionStatus(ConnectionStatus.CONNECTED);
							gameInstancePlayer.setGameInstanceConnectionStatus(ConnectionStatus.CONNECTED);
							gameInstanceRepository.save(gameInstance);
							player.usernameClientData.sessionId = gameInstancePlayer.getSessionId();
							logger.info("WebSocket Reconnection Made Session Id: " + gameInstancePlayer.getSessionId());
							break;
						}
					}
					//User already exists in the game, maybe they are trying to reconnect?
					player.playerVM.reconnect();
					metricsService.logServerMessage(startLoggingGameInstanceDto.id, LogEventGamePlayerServerType.RECONNECT, "Reconnecting " + usernameDto.usernameId);
					ConnectResponseMessage msg = new ConnectResponseMessage();
					msg.team = player.teamPlayer.team;
					msg.player = player.teamPlayer.player;
					msg.code = Code.RECONNECT;
					return msg;
				}
			}
		}
		
		//Check if someone is already occupying their team / player
		for(Player player : players) {
			if(player.teamPlayer.team == connect.team && player.teamPlayer.player == connect.player) {
				//That player already exists!
				ConnectResponseMessage msg = new ConnectResponseMessage();
				msg.code = Code.FAIL;
				return msg;
			}
		}
		
		//They passed our tests, they can join
		UsernameClientData usernameClientData = new UsernameClientData(usernameDto, SimpAttributesContextHolder.currentAttributes().getSessionId());
		
		//Get the team palyer
		TeamPlayer teamPlayer = new TeamPlayer(connect.team, connect.player);
		
		//Store the player data
		Player player = new Player(usernameClientData, teamPlayer);
		
		//Save before starting, so a failure doesn't leave the place taken
		GameInstancePlayer savedPlayer = new GameInstancePlayer(usernameDto.tempPlayer, usernameDto.usernameId, usernameClientData.sessionId, ConnectionStatus.CONNECTED, ConnectionStatus.CONNECTED, GameStatus.GAME_RUNNING);
		gameInstance.getPlayers().add(savedPlayer);
		try {
			gameInstance = gameInstanceRepository.save(gameInstance);
		} catch (RuntimeException e) {
			gameInstance.getPlayers().remove(savedPlayer);
			throw e;
		}
		
		player.playerVM = StartPlayerVM(player);
		
		//Add the player to a list
		players.add(player);
		
		//Log the event
		logger.info("user " + player.usernameClientData.username.usernameId + " joined" + " playing the game" + "\"" + game.gameId + "\"" + " with SessionID: " + "\"" + usernameClientData.sessionId + "\"");
		metricsService.logServerMessage(startLoggingGameInstanceDto.id, LogEventGamePlayerServerType.CONNECT, "user " + player.usernameClientData.username.usernameId + " joined" + " playing the game" + "\"" + game.gameId + "\"" + " with SessionID: " + "\"" + usernameClientData.sessionId + "\"");
		
		ConnectResponseMessage msg = new ConnectResponseMessage();
		msg.team = teamPlayer.team;
		msg.player = teamPlayer.player;
		msg.code = Code.SUCCESS;
		return msg;
	}
	
	public void userDisconnect(int team, int playerNum) {
		synchronized(lock) {
			//When the game is stopping, everyone is already leaving
			if(closed) { return; }
			for(Player player : players) {
				if(player.teamPlayer.team == team && player.teamPlayer.player == playerNum) {
					//Log the event
					logger.info("User " + player.usernameClientData.username.usernameId+ " is disconnecting... with SessionID: " + SimpAttributesContextHolder.currentAttributes().getSessionId());
					metricsService.logServerMessage(startLoggingGameInstanceDto.id, LogEventGamePlayerServerType.DISCONNECT, "User " + player.usernameClientData.username.usernameId+ " is disconnecting... with SessionID: " + SimpAttributesContextHolder.currentAttributes().getSessionId());
					
					//Stop the VM's thread
					player.playerVM.shutdown();

					//Remove the player
					players.remove(player);
					
					//Last, so the player has left even if saving fails
					for(GameInstancePlayer gameInstancePlayer : gameInstance.getPlayers()) {
						if(gameInstancePlayer.getUsernameId().equals(player.usernameClientData.username.usernameId)) {
							gameInstancePlayer.setWebSocketConnectionStatus(ConnectionStatus.DISCONNECTED);
							gameInstancePlayer.setGameInstanceConnectionStatus(ConnectionStatus.DISCONNECTED);
						}
					}
					gameInstanceRepository.save(gameInstance);
					break;
				}
			}
		}
	}
	
	/** The player's WebSocket closed, but they can still reconnect. Returns false if they aren't in this game. */
	public boolean sessionDisconnected(String sessionId) {
		synchronized(lock) {
			Player player = searchPlayers(sessionId);
			if(player == null) { return false; }
			if(closed) { return true; }
			for(GameInstancePlayer gameInstancePlayer : gameInstance.getPlayers()) {
				if(gameInstancePlayer.getUsernameId().equals(player.usernameClientData.username.usernameId)) {
					gameInstancePlayer.setWebSocketConnectionStatus(ConnectionStatus.DISCONNECTED);
				}
			}
			gameInstanceRepository.save(gameInstance);
			return true;
		}
	}
	
	/** Called by a player's VM when their game has ended. */
	public void playerEnded(Player player) {
		synchronized(lock) {
			//The row is about to be deleted, and saving would bring it back or clash with that
			if(closed) { return; }
			for(GameInstancePlayer gameInstancePlayer : gameInstance.getPlayers()) {
				if(gameInstancePlayer.getUsernameId().equals(player.usernameClientData.username.usernameId)) {
					gameInstancePlayer.setGameStatus(GameStatus.GAME_ENDED);
					gameInstanceRepository.save(gameInstance);
					break;
				}
			}
		}
	}
	
	/** Whether the user has joined this game, even if they have left since. */
	public boolean hasJoined(String usernameId) {
		synchronized(lock) {
			return gameInstance.getPlayers().stream().anyMatch(player -> player.getUsernameId().equals(usernameId));
		}
	}
	
	private PlayerVMService StartMasterVM() {
		UsernameDto usernameDto = new UsernameDto();
		usernameDto.usernameId = "MasterVM";
		Player player = new Player(new UsernameClientData(usernameDto, null), new TeamPlayer(-1, -1));

		PlayerVMService service = context.getBean(PlayerVMService.class);
		service.setupVariables(this, player, transpiledGame.replace("running : true", "running : false"));
		service.start();
		return service;
	}
	
	private PlayerVMService StartPlayerVM(Player player) {
		
		PlayerVMService service = context.getBean(PlayerVMService.class);
		service.setupVariables(this, player, transpiledGame);
		service.start();
		
		return service;
	}
		
	public List<PlayerAvaliableMessage> getTeamsAndPlayers(String usernameId) {

		List<PlayerAvaliableMessage> teamPlayers = new ArrayList<PlayerAvaliableMessage>();
		
		if(!debugInstance) {
			for(Player player : players) {
				if(player.usernameClientData.username.usernameId.equals(usernameId)) {
					PlayerAvaliableMessage msg = new PlayerAvaliableMessage();
					msg.team = player.teamPlayer.team;
					msg.player = player.teamPlayer.player;
					teamPlayers.add(msg);
					return teamPlayers;
				}
			}
		}
		
		for(int i = 0; i < game.teamCount; i++) {
			for(int n = 0; n < game.playersPerTeam; n++) {
				boolean alreadyExists = false;
				for(Player p : players) {
					if(p.teamPlayer.team == i && p.teamPlayer.player == n) {
						alreadyExists = true;
					}
				}
				if(!alreadyExists) {
					PlayerAvaliableMessage msg = new PlayerAvaliableMessage();
					msg.team = i;
					msg.player = n;
					teamPlayers.add(msg);
				}
			}
		}
		
		return teamPlayers;
	}
	
	/**
	 * Stops the game and tells the players. Returns false if it was already stopped. If this throws, the
	 * game has ended for the players but is still in the database, and it can be called again.
	 */
	public boolean shutdown() {
		synchronized(stopLock) {
			if(stopped) { return false; }
			synchronized(lock) {
				closed = true;
				for(Player player : players) {
					player.playerVM.shutdown();
				}
			}
			awaitPlayerVMs();
			synchronized(lock) {
				gameInstance.setEndTime(Timestamp.from(Instant.now()));
				gameInstance.setDuration(gameInstance.getEndTime().getTime() - gameInstance.getStartTime().getTime());
				gameInstance.setGameEnded(true);
				gameInstanceRepository.delete(gameInstance);
			}
			running = false;
			stopped = true;
		}
		logger.info("Game Instance: " + gameInstance.getGameInstanceId() + " stopped! No longer playing the game: " + game.gameId);
		metricsService.logServerMessage(startLoggingGameInstanceDto.id, LogEventGamePlayerServerType.GAME_INSTANCE_STOPPED, "Game Instance: " + gameInstance.getGameInstanceId() + " stopped! No longer playing the game: " + game.gameId);
		metricsService.stopLoggingGameInstance(startLoggingGameInstanceDto.id);
		return true;
	}
	
	private void awaitPlayerVMs() {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(stopLimitSeconds);
		try {
			for(Player player : players) {
				if(!player.playerVM.awaitEnd(deadline)) {
					logger.warn("The VM " + player.playerVM.getName() + " is still running after its game was stopped");
				}
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
	
	public List<Map<String,String>> getPlayerUserList() {
		List<Map<String, String>> playerUserList = new ArrayList<Map<String, String>>();
		for(Player player : players) {
			Map<String, String> map = new HashMap<String, String>();
			if(player.usernameClientData.username.tempPlayer) {
				map.put("key", "Team " + (player.teamPlayer.team + 1) + " Player " + (player.teamPlayer.player + 1) + " ( " + player.usernameClientData.username.usernameId + " ) (guest)");
			} else {
				map.put("key", "Team " + (player.teamPlayer.team + 1) + " Player " + (player.teamPlayer.player + 1) + " ( " + player.usernameClientData.username.usernameId + " )");
			}
			playerUserList.add(map);
		}
		return playerUserList;
	}
	
	@MessageMapping("/gameInstance/{gameInstanceId}/singleButtonPress/{usernameId}/{team}/{player}")
	public String singleButtonPress(@DestinationVariable int gameInstanceId, @DestinationVariable String usernameId, @DestinationVariable int team, @DestinationVariable int player, @RequestBody SingleButtonPressMessage msg) {
		for(GameInstanceService gameInstance : gameInstanceController.gameInstances) {
			if(gameInstance.getGameInstance().getGameInstanceId().equals(gameInstanceId)) {
				for(Player p : gameInstance.players) {
					if(p.teamPlayer.team == team && p.teamPlayer.player == player) {
						p.playerVM.unblock(msg);
					}
				}
			}
		}
		metricsService.logServerCommunication(gameInstanceId, team, player, DataDirection.SERVER_RECEIVE, Output.NONE, Input.SINGLE_BUTTON_PRESS, MetricsService.convertMessage(msg));
		return "";
	}
	
	@MessageMapping("/gameInstance/{gameInstanceId}/sequenceButtonPress/{usernameId}/{team}/{player}")
	public String sequenceButtonPress(@DestinationVariable int gameInstanceId, @DestinationVariable String usernameId, @DestinationVariable int team, @DestinationVariable int player, @RequestBody SequenceButtonPressMessage msg) {
		for(GameInstanceService gameInstance : gameInstanceController.gameInstances) {
			if(gameInstance.getGameInstance().getGameInstanceId().equals(gameInstanceId)) {
				for(Player p : gameInstance.players) {
					if(p.teamPlayer.team == team && p.teamPlayer.player == player) {
						p.playerVM.unblock(msg);
					}
				}
			}
		}
		metricsService.logServerCommunication(gameInstanceId, team, player, DataDirection.SERVER_RECEIVE, Output.NONE, Input.SEQUENCE_BUTTON_PRESS, MetricsService.convertMessage(msg));
		return "";
	}
	
	@MessageMapping("/gameInstance/{gameInstanceId}/keyboardInput/{usernameId}/{team}/{player}")
	public String keyboardInput(@DestinationVariable int gameInstanceId, @DestinationVariable String usernameId, @DestinationVariable int team, @DestinationVariable int player, @RequestBody KeyboardInputMessage msg) {
		for(GameInstanceService gameInstance : gameInstanceController.gameInstances) {
			if(gameInstance.getGameInstance().getGameInstanceId().equals(gameInstanceId)) {
				for(Player p : gameInstance.players) {
					if(p.teamPlayer.team == team && p.teamPlayer.player == player) {
						p.playerVM.unblock(msg);
					}
				}
			}
		}
		metricsService.logServerCommunication(gameInstanceId, team, player, DataDirection.SERVER_RECEIVE, Output.NONE, Input.KEYBOARD_INPUT, MetricsService.convertMessage(msg));
		return "";
	}
	
	@MessageMapping("/gameInstance/{gameInstanceId}/photoCheck/{usernameId}/{team}/{player}")
	public String photoCheck(@DestinationVariable int gameInstanceId, @DestinationVariable String usernameId, @DestinationVariable int team, @DestinationVariable int player, @RequestBody PhotoCheckMessage msg) {
		for(GameInstanceService gameInstance : gameInstanceController.gameInstances) {
			if(gameInstance.getGameInstance().getGameInstanceId().equals(gameInstanceId)) {
				for(Player p : gameInstance.players) {
					if(p.teamPlayer.team == team && p.teamPlayer.player == player) {
						p.playerVM.unblock(msg);
					}
				}
			}
		}
		metricsService.logServerCommunication(gameInstanceId, team, player, DataDirection.SERVER_RECEIVE, Output.NONE, Input.PHOTO_CHECK, MetricsService.convertMessage(msg));
		return "";
	}
	
	@MessageMapping("/gameInstance/{gameInstanceId}/randomInput/{usernameId}/{team}/{player}")
	public String RandomInput(@DestinationVariable int gameInstanceId, @DestinationVariable String usernameId, @DestinationVariable int team, @DestinationVariable int player, @RequestBody EmptyMessage msg) {
		for(GameInstanceService gameInstance : gameInstanceController.gameInstances) {
			if(gameInstance.getGameInstance().getGameInstanceId().equals(gameInstanceId)) {
				for(Player p : gameInstance.players) {
					if(p.teamPlayer.team == team && p.teamPlayer.player == player) {
						p.playerVM.unblock(msg);
					}
				}
			}
		}
		metricsService.logServerCommunication(gameInstanceId, team, player, DataDirection.SERVER_RECEIVE, Output.NONE, Input.RANDOM, MetricsService.convertMessage(msg));
		return "";
	}
	
	public Player searchPlayers(String sessionId) {
		for(Player player : players) {
			if(player.usernameClientData.sessionId.equals(sessionId)) {
				return player;
			}
			
		}
		return null;
	}
	
	public void addMessage(IMessage message) {
		this.messages.add(message);
	}

	public GameDto getGame() {
		return game;
	}

	public UsernameDto getUsername() {
		return username;
	}

	public GameInstance getGameInstance() {
		return gameInstance;
	}
	
	public PlayerVMService getMasterPlayerVMService() {
		return masterPlayerVMService;
	}

	public StartLoggingGameInstanceDto getStartLoggingGameInstanceDto() {
		return startLoggingGameInstanceDto;
	}

	public void setStartLoggingGameInstanceDto(StartLoggingGameInstanceDto startLoggingGameInstanceDto) {
		this.startLoggingGameInstanceDto = startLoggingGameInstanceDto;
	}

}
