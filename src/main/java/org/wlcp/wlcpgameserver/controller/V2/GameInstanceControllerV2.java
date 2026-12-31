package org.wlcp.wlcpgameserver.controller.V2;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.wlcp.wlcpgameserver.controller.GameInstanceController;
import org.wlcp.wlcpgameserver.datamodel.master.GameInstance;
import org.wlcp.wlcpgameserver.dto.AutoReconnectDto;
import org.wlcp.wlcpgameserver.dto.EditorGameDto;
import org.wlcp.wlcpgameserver.dto.StartDebugGameInstanceDto;
import org.wlcp.wlcpgameserver.dto.StartGameInstanceDto;
import org.wlcp.wlcpgameserver.dto.StopGameInstanceDto;
import org.wlcp.wlcpgameserver.dto.UsernameDto;
import org.wlcp.wlcpgameserver.feignclient.EditorGameFeignClient;
import org.wlcp.wlcpgameserver.feignclient.TranspilerFeignClient;
import org.wlcp.wlcpgameserver.feignclient.UsernameFeignClient;
import org.wlcp.wlcpgameserver.repository.GameInstanceRepository;
import org.wlcp.wlcpgameserver.service.impl.GameInstanceService;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import feign.FeignException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;

@Controller
@RequestMapping("/gameInstanceController/v2")
public class GameInstanceControllerV2 {

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
	private GameInstanceRepository gameInstanceRepository;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private EditorGameFeignClient editorGameFeignClient;

    @Autowired
    private UsernameFeignClient usernameFeignClient;

    @Autowired
    private TranspilerFeignClient transpilerFeignClient;

    /** Holds the running instances, for both versions of the API. */
    @Autowired
    private GameInstanceController gameInstanceController;

    @GetMapping("/validateGamePin/{gamePin}")
    public ResponseEntity<Boolean> validateGamePin(@PathVariable int gamePin) { 
        return ResponseEntity.ok().body(gameInstanceRepository.findById(gamePin).isPresent());
    }

    @GetMapping("/checkForAutoReconnect")
    public ResponseEntity<AutoReconnectDto> checkForAutoReconnect(HttpServletRequest request, HttpServletResponse response) throws JsonMappingException, JsonProcessingException, UnsupportedEncodingException {
        // Retrieve cookies from the request
        Cookie[] cookies = request.getCookies();
        
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if ("lastConnectedGameInstance".equals(cookie.getName())) {
                    AutoReconnectDto autoReconnectDto = objectMapper.readValue(URLDecoder.decode(cookie.getValue(), StandardCharsets.UTF_8.name()), AutoReconnectDto.class);
                    if(gameInstanceRepository.findById(Integer.valueOf(autoReconnectDto.gameInstanceId)).isPresent()) {
                        return ResponseEntity.ok(autoReconnectDto);
                    } else {
                        Cookie gameSessionCookie = new Cookie("lastConnectedGameInstance", null);
                        gameSessionCookie.setMaxAge(0); // Cookie expires after 24 hours
                        gameSessionCookie.setPath("/"); // Available for the entire application
                        gameSessionCookie.setHttpOnly(true); // Optional: makes the cookie not accessible via JavaScript (for security)
                        
                        // Add the cookie to the response
                        response.addCookie(gameSessionCookie);
                        return ResponseEntity.ok().body(new AutoReconnectDto());
                    }
                }
            }
        }
        return ResponseEntity.ok().body(new AutoReconnectDto());
    }

    @PostMapping("/setupAutoReconnect")
    public ResponseEntity<AutoReconnectDto> setupAutoReconnect(@RequestBody AutoReconnectDto entity, HttpServletResponse response) throws JsonProcessingException, UnsupportedEncodingException {
        
        Cookie gameSessionCookie = new Cookie("lastConnectedGameInstance", URLEncoder.encode(objectMapper.writeValueAsString(entity), StandardCharsets.UTF_8.name()));
        gameSessionCookie.setMaxAge(60 * 60 * 24); // Cookie expires after 24 hours
        gameSessionCookie.setPath("/"); // Available for the entire application
        gameSessionCookie.setHttpOnly(true); // Optional: makes the cookie not accessible via JavaScript (for security)
        
        // Add the cookie to the response
        response.addCookie(gameSessionCookie);
        
        return ResponseEntity.ok(entity);
    }    

    /** The user's running instances of games from the new editor, without debug instances. */
    @GetMapping("/gameInstances")
    public ResponseEntity<List<GameInstance>> getGameInstances(@RequestParam("usernameId") String usernameId) {
        // The database can still have instances from before a server restart, and doesn't know which editor a game is from
        Set<Integer> runningEditorInstanceIds = gameInstanceController.gameInstances.stream()
            .filter(GameInstanceService::isEditorGame)
            .map(instance -> instance.getGameInstance().getGameInstanceId())
            .collect(Collectors.toSet());
        return ResponseEntity.ok(gameInstanceRepository.findByUsernameIdAndDebugInstance(usernameId, false).stream()
            .filter(instance -> runningEditorInstanceIds.contains(instance.getGameInstanceId()))
            .collect(Collectors.toList()));
    }

    /** Starts an instance of a game from the new editor. gameId is the game's UUID. */
    @PostMapping("/startGameInstance")
    public ResponseEntity<GameInstance> startGameInstance(@RequestBody StartGameInstanceDto startGameInstanceDto, @RequestHeader("Authorization") String bearerToken) throws InterruptedException {
        EditorGameDto editorGameDto;
        UsernameDto usernameDto;
        String transpiledGame;
        try {
            editorGameDto = editorGameFeignClient.getGame(startGameInstanceDto.gameId, bearerToken);
            usernameDto = usernameFeignClient.getUsername(startGameInstanceDto.usernameId, bearerToken);
            if(editorGameDto == null || usernameDto == null) {
                return ResponseEntity.notFound().build();
            }
            transpiledGame = transpilerFeignClient.transpileEditorGame(editorGameDto.id, bearerToken);
        } catch (FeignException.FeignClientException e) {
            // For example 404 when the game doesn't exist or isn't the caller's
            return ResponseEntity.status(e.status()).build();
        }
        try {
            return ResponseEntity.ok(startInstance(editorGameDto, transpiledGame, usernameDto, false));
        } catch (IllegalStateException e) {
            // The service has logged why
            return ResponseEntity.internalServerError().build();
        }
    }

    /**
     * Starts a debug instance of a game from the new editor. gameId is the game's UUID, and
     * archivedGame is ignored: the new editor has no archive.
     */
    @PostMapping("/startDebugGameInstance")
    public ResponseEntity<Integer> startDebugGameInstance(@RequestBody StartDebugGameInstanceDto startDebugGameInstance, @RequestHeader("Authorization") String bearerToken) throws InterruptedException {
        EditorGameDto editorGameDto;
        UsernameDto usernameDto;
        try {
            editorGameDto = editorGameFeignClient.getGame(startDebugGameInstance.gameId, bearerToken);
            usernameDto = usernameFeignClient.getUsername(startDebugGameInstance.usernameId, bearerToken);
        } catch (FeignException.FeignClientException e) {
            // For example 404 when the game doesn't exist or isn't the caller's
            return ResponseEntity.status(e.status()).body(-1);
        }
        if(editorGameDto == null || usernameDto == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(-1);
        }

        // A user has one debug instance at a time
        GameInstanceService runningInstance = findDebugInstance(usernameDto.usernameId);
        if(runningInstance != null && !Boolean.TRUE.equals(startDebugGameInstance.restart)) {
            runningInstance.used();
            return ResponseEntity.ok(runningInstance.getGameInstance().getGameInstanceId());
        }

        // Before stopping the running instance, so it is kept if the game can't be transpiled
        String transpiledGame;
        try {
            transpiledGame = transpilerFeignClient.transpileEditorGame(editorGameDto.id, bearerToken);
        } catch (FeignException.FeignClientException e) {
            return ResponseEntity.status(e.status()).body(-1);
        }

        if(runningInstance != null) {
            runningInstance.shutdown();
            gameInstanceController.gameInstances.remove(runningInstance);
        }

        try {
            return ResponseEntity.ok(startInstance(editorGameDto, transpiledGame, usernameDto, true).getGameInstanceId());
        } catch (IllegalStateException e) {
            // The service has logged why
            return ResponseEntity.internalServerError().body(-1);
        }
    }

    /** Stops a running instance, debug or not, of a game from the new editor. */
    @PostMapping("/stopGameInstance")
    public ResponseEntity<GameInstance> stopGameInstance(@RequestBody StopGameInstanceDto stopGameInstanceDto) {
        for(GameInstanceService instance : gameInstanceController.gameInstances) {
            if(instance.isEditorGame() && instance.getGameInstance().getGameInstanceId().equals(stopGameInstanceDto.gameInstanceId)) {
                // Another request, or AbandonedGameService, may have just stopped it
                boolean running = gameInstanceRepository.existsById(stopGameInstanceDto.gameInstanceId);
                // Removed only after it has stopped, so that a stop that failed can be tried again
                boolean stopped = running && instance.shutdown();
                gameInstanceController.gameInstances.remove(instance);
                if(stopped) {
                    return ResponseEntity.ok(instance.getGameInstance());
                }
                break;
            }
        }
        return ResponseEntity.notFound().build();
    }

    private GameInstance startInstance(EditorGameDto editorGameDto, String transpiledGame, UsernameDto usernameDto, boolean debugInstance) throws InterruptedException {
        GameInstanceService service = context.getBean(GameInstanceService.class);
        service.setupVariables(editorGameDto, transpiledGame, usernameDto, debugInstance);
        service.startAndWait();
        gameInstanceController.gameInstances.add(service);
        return service.getGameInstance();
    }

    private GameInstanceService findDebugInstance(String usernameId) {
        List<GameInstance> foundGameInstances = gameInstanceRepository.findByUsernameIdAndDebugInstance(usernameId, true);
        if(!foundGameInstances.isEmpty()) {
            for(GameInstanceService instance : gameInstanceController.gameInstances) {
                if(instance.getGameInstance().getGameInstanceId().equals(foundGameInstances.get(0).getGameInstanceId())) {
                    return instance;
                }
            }
        }
        return null;
    }

}
