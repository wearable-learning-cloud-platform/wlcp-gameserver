package org.wlcp.wlcpgameserver.service.impl;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.wlcp.wlcpgameserver.controller.GameInstanceController;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

/** Stops games that nobody has been connected to for a while, as their owners often forget to. */
@Service
public class AbandonedGameService {
	
	private final Logger logger = LoggerFactory.getLogger(AbandonedGameService.class);
	private final GameInstanceController gameInstanceController;
	private final long abandonedAfterMinutes;
	private ScheduledExecutorService checker;
	
	/** With 0 minutes, games are never stopped. */
	public AbandonedGameService(GameInstanceController gameInstanceController, @Value("${abandoned-game-minutes:30}") long abandonedAfterMinutes) {
		this.gameInstanceController = gameInstanceController;
		this.abandonedAfterMinutes = abandonedAfterMinutes;
	}
	
	@PostConstruct
	void start() {
		if(abandonedAfterMinutes <= 0) { return; }
		checker = Executors.newSingleThreadScheduledExecutor(task -> {
			Thread thread = new Thread(task, "WLCP-abandoned-games");
			thread.setDaemon(true);
			return thread;
		});
		checker.scheduleWithFixedDelay(() -> stopAbandonedGames(TimeUnit.MINUTES.toNanos(abandonedAfterMinutes)), 1, 1, TimeUnit.MINUTES);
	}
	
	@PreDestroy
	void stop() {
		if(checker != null) { checker.shutdownNow(); }
	}
	
	/** Stops and forgets every game that has been unused for this long. */
	public void stopAbandonedGames(long nanoseconds) {
		for(GameInstanceService instance : gameInstanceController.gameInstances) {
			try {
				if(instance.stopIfAbandoned(nanoseconds)) {
					gameInstanceController.gameInstances.remove(instance);
				}
			} catch (Throwable t) {
				//It stays in the list, so the next check tries again. An exception here would end the checks
				logger.error("Game Instance: " + instance.getGameInstance().getGameInstanceId() + " is abandoned, but could not be stopped", t);
			}
		}
	}
}
