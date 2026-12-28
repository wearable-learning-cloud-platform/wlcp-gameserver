package org.wlcp.wlcpgameserver.dto;

/** A game from the new editor (wlcp-api: EditorGameDtos.GameDetail), without its diagram: wlcp-transpiler reads that. */
public class EditorGameDto {

	public String id;
	public String name;
	public Integer teamCount;
	public Integer playerCount;
	public Long version;
	
}
