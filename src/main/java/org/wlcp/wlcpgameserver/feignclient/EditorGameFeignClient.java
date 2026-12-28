package org.wlcp.wlcpgameserver.feignclient;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.wlcp.wlcpgameserver.dto.EditorGameDto;

@FeignClient(contextId="editor-game-client", name="wlcp-api", url="${wlcp-api-url:}")
public interface EditorGameFeignClient {
	
	/** Only finds games owned by the token's user, so this needs the caller's token, not the server's. */
    @RequestMapping(method=RequestMethod.GET, value="/api/v2/games/{id}")
    EditorGameDto getGame(@PathVariable("id") String id, @RequestHeader("Authorization") String bearerToken);

}
