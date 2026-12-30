# Game server TODO: show stoppers and concurrency

Review of the game instance controllers (V1 and V2), `GameInstanceService` and `PlayerVMService`.
Written 2026-12-30 against commit `81922b0` on `wlcp-ui-nextgen`; line numbers are from then.
No code was changed.

**The threading is not safe as it stands.** Items 1-9 can hang, crash or corrupt a running game.

- **Reproduced** means a test on a copy of this repo showed it, with the other services, and usually
  the phone connection, mocked. The tests aren't in this repo.
- **From reading** means the code allows it but it hasn't been run. Start those with a failing test.

Paths are under `src/main/java/org/wlcp/wlcpgameserver/`. Short names used below:

| Name | File |
|---|---|
| `ControllerV1` | `controller/GameInstanceController.java` |
| `ControllerV2` | `controller/V2/GameInstanceControllerV2.java` |
| `GameInstanceService` | `service/impl/GameInstanceService.java` |
| `PlayerVMService` | `service/impl/PlayerVMService.java` |

## How the threads fit together

| Thread | What it touches |
|---|---|
| HTTP request threads | Start, stop and list instances; `shutdown()` runs script code in every player's engine |
| WebSocket inbound pool, shared by all games | Connect, reconnect, disconnect and every player input |
| One thread per game instance | Setup, then an empty loop |
| One thread per player, plus a short-lived master VM thread | Runs the game script |
| One thread per time-out | Sets `timerElapsed` |
| One new thread per metrics call | Runs script code in the player's engine |

Almost nothing coordinates them. The only lock is `masterGlobalVariableMutex`, and item 2 is a bug in it.

## Suggested order

1. Small, separate fixes: 1, 2, 3, 6 and 8.
2. Input handling in `PlayerVMService`, as one change: 4, 5, 10 and 11.
3. Joining, leaving and stopping in `GameInstanceService`, as one change: 7, 9, 12 and 13.

## Show stoppers

- [ ] **1. A failed start hangs the request forever**
  - Problem: `setup()` (`GameInstanceService:150-162`) only calls `done.countDown()` if everything
    works. If it throws, the caller waits forever in `done.await()` (`ControllerV1:82`, `:121`, `:128`;
    `ControllerV2:217`). Each attempt uses up a request thread, and the broken instance stays listed.
  - Triggers:
    - Metrics is down (V1 and V2). `startLoggingGameInstance` returns `null` on any error, and
      line 158 then reads its `id`. **So no game can start while metrics is down.**
    - Transpiling fails (V1 only; V2 transpiles before starting).
    - The database save fails. `gameInstance` then stays `null`, so item 3 becomes permanent.
  - Reproduced: with metrics or the transpiler failing, the request was still blocked after 5 seconds.
  - Fix: count down in a `finally`, record the failure, remove the instance and its database row, and
    return an error. Wait with a time limit. Don't let a metrics failure stop a game.

- [ ] **2. One bad expression locks variables for every player**
  - Problem: `getGlobalVariableMaster` and `setGlobalVariableMaster` (`PlayerVMService:483-499`) don't
    release the mutex if the script throws. Every later variable call in that game waits forever, and
    `shutdown()` can't end those threads.
  - The same happens if a player uses a variable before the master VM has created its engine:
    `setup()` doesn't wait for the master VM to be ready.
  - Reproduced: one player's bad expression left a second player stuck, still alive after shutdown.
  - Fix: release in a `finally`, and wait for the master VM before `done.countDown()`.
  - Also item 4 in the wlcp-transpiler TODO.

- [ ] **3. Starting any game briefly breaks all the others**
  - Problem: an instance is added to `gameInstances` before its `gameInstance` is set
    (`ControllerV1:80-81`, `:119-120`, `:126-127`; `ControllerV2:215-216`). Until the database save
    finishes, code that loops over the list calls `getGameInstance().getGameInstanceId()` on `null`.
  - Effect: button presses, joins, disconnects and lookups for **other** games can throw and be lost.
  - Reproduced: during 20 starts, 6,824 of 47,807 constant lookups threw `NullPointerException`.
  - Fix: add the instance only after `done.await()` succeeds. A `ConcurrentHashMap` keyed by instance
    id would also replace all the loops.

- [ ] **4. Two inputs close together can kill a player's game**
  - Problem: `unblock()` (`PlayerVMService:161-168`) and the input methods share plain fields.
    - `block = false` is set before `blockMessage`, so the VM can wake up and read `null` or the
      previous answer.
    - The input methods set `block = true` before `lastSentPacket`. A second press landing between
      them passes the old type check, and the VM then casts it to the wrong type.
    - The fields aren't `volatile`, so Java doesn't guarantee that other threads see the changes.
  - Effect: `run()` only catches two checked exceptions, so the thread dies and the player's screen
    freezes with no message.
  - Reproduced under constant input: 5 crashes in 9,939 prompts with two input types, and 8 in 14,525
    with one. It will be much rarer in normal play, but a double tap is enough to risk it.
  - Fix: replace the flags with one `BlockingQueue` of events (input, reconnect, time-out, shutdown)
    that only the VM thread reads. Catch and log everything in `run()`, and tell the player.

- [ ] **5. A reconnect can run the game on a WebSocket thread**
  - Problem: when `block` is false, `reconnect()` (`PlayerVMService:170-184`) calls the script's `start`
    on the calling thread. `block` is also false for up to about 17 ms after each input, and after a
    crash (item 4).
  - Effect:
    - The WebSocket thread is held until that player's game ends. The pool is shared, so enough of
      these stop input for every game on the server.
    - If the VM thread is alive, two threads run the same script and engine at once.
    - The player never gets their connection result.
  - The wlcp-vd client reconnects by itself, so unreliable Wi-Fi is enough to trigger this.
  - Reproduced: a reconnect right after a button press was still blocked after 4 seconds, and the next
    state was sent twice.
  - Fix: only ever signal the VM thread. If it has ended, start a new one.

- [ ] **6. An old time-out moves a player out of a later state**
  - Problem: `Timer()` (`PlayerVMService:466-481`) is never cancelled. If the player answers first, it
    still sets `timerElapsed` later, and whichever state is then waiting jumps to the old target.
    Reconnecting also starts a second timer for the same state.
  - Reproduced: a player answered A, moved to B, and was sent to A's time-out state 3 seconds later.
  - Fix: cancel the timer and clear `timerElapsed` whenever the state is left.
  - Also item 12 in the wlcp-transpiler TODO, which lists it as not tested.

- [ ] **7. Stopping a game can fail, and often doesn't tell the players**
  - Problem: `shutdown()` (`GameInstanceService:341-353`) signals the VMs and deletes the database row
    without waiting for them. Each VM then saves the same row in `endOfGame()`
    (`PlayerVMService:112-121`), before it sends `gameEnded`.
  - Reproduced, 12 stops each:

    | Players | Stops that threw | `gameEnded` sent |
    |---|---|---|
    | 1 | 0 | 0 of 12 |
    | 6 | 3 (database deadlock or integrity error) | 55 of 72 |

  - After a failed stop the row remains, so its PIN still validates. V1 can retry. V2 has already
    removed the instance from the list (`ControllerV2:202`), so it can't be stopped again.
  - Also: stopping, or a player leaving, before that player's engine is ready throws
    `NullPointerException` in `PlayerVMService.shutdown()` (line 127), because `scriptEngine` is still
    `null`. Reproduced: the row stayed and the player's thread kept running.
  - Fix: set `shutdown` first and don't touch the engine from outside. Send `gameEnded` before saving.
    Wait for the VM threads, with a limit, then delete the row. Clean up even if one step fails.

- [ ] **8. Script engines are used by several threads at once**
  - Problem: Nashorn engines aren't thread-safe. `MetricsServiceImpl:57` reads and evaluates script in
    a player's engine from another thread, on every state and transition, while the VM is using it.
    `PlayerVMService.shutdown()` does the same from request threads.
  - Effect: unpredictable script state or errors. Metrics hides its own errors, and may record
    the wrong state.
  - From reading: the cross-thread use is certain, but no corruption was observed.
  - Fix: read the state on the VM thread and pass plain values to metrics.

- [ ] **9. Two players can take the same place**
  - Problem: `userConnect` (`GameInstanceService:182-255`) checks that a place is free and adds the
    player later, with no lock. The WebSocket pool can run two connects at once.
  - Effect: both are told `SUCCESS`, and one input drives both games. One user connecting twice
    can also get two VMs.
  - Reproduced with simultaneous connects: both succeeded in 19 of 20 races between two users, and in
    15 of 20 double connects by one user.
  - Fix: use one lock per game instance for connect, disconnect and shutdown. Keep the username
    lookup, a network call, outside the lock.

## High

- [ ] **10. A late press can answer the next question**
  - Problem: inputs don't say which prompt they answer. If the next state takes the same input type, a
    double tap or delayed message answers it too.
  - From reading.
  - Fix: put an id on each prompt, have the client return it, and ignore any other. Needs a
    client change.

- [ ] **11. Reconnecting after the game ended can show nothing**
  - Problem: if the last move was a time-out, `block` is still true when the VM thread ends.
    `reconnect()` then sets a flag that nothing reads.
  - Reproduced: the server answered `RECONNECT` and then sent nothing.
  - Fix: covered by the fix for item 5.

- [ ] **12. The saved player list is shared without a lock**
  - Problem: `gameInstance.getPlayers()` is an ordinary list that request, WebSocket and VM threads all
    read and change. `userConnect` also replaces `gameInstance` with the saved copy, so another thread
    can update the old one.
  - Effect: `ConcurrentModificationException`, lost status changes and database deadlocks. In
    `endOfGame()` it means the player isn't told the game ended.
  - Reproduced: 2 of the 40 races in item 9 threw it.
  - Also: `userDisconnect` never removes the player from this list. Someone who left and looks
    for a place gets every free place marked `USERNAME_EXISTS` (`ControllerV1:158-165`).
  - Fix: use the lock from item 9, and remove players who leave.

- [ ] **13. A player who joins during a stop is left running**
  - Problem: `shutdown()` only stops players already in the list. One added just after gets a VM thread
    that nothing will stop.
  - From reading.
  - Fix: under the lock from item 9, mark the instance as closed and refuse new players.

- [ ] **14. Abandoned games never stop**
  - Problem: the shutdown timer is commented out (`GameInstanceService:160`). A game nobody stops keeps
    a thread for itself and one per unfinished player, each waking about 60 times a second, plus a
    script engine per player.
  - Effect: threads and memory grow until the server is restarted.
  - From reading.
  - Fix: restore it after items 7 and 9. It must also remove the instance from `gameInstances`, which
    the current version doesn't. The instance's own loop does nothing and can be deleted.

- [ ] **15. Every metrics call starts a new thread**
  - Problem: `AsyncConfig` defines a pool of 4, but `@Async` doesn't use it. Spring finds several
    executors, none named `taskExecutor`, and falls back to one new thread per call with no limit.
  - Effect: each state and input makes several calls. If metrics is slow, threads pile up for as long
    as the 60-second time-out.
  - Reproduced: the calls ran on `SimpleAsyncTaskExecutor-N` threads.
  - Fix: name the pool in `@Async("threadPoolTaskExecutor")`, and give it a queue limit that drops
    metrics when full. Its queue is unlimited today.

- [ ] **16. Messages to a phone can arrive out of order**
  - Problem: `WebSocketConfig:67-70` doesn't preserve order, and Spring sends from several threads. An
    older screen can arrive after a newer one and stay there. Incoming messages have the same
    problem, such as a disconnect and a connect.
  - Confirmed: `preservePublishOrder` is false. Wrong order itself wasn't observed.
  - Fix: call `setPreservePublishOrder(true)` on the broker registry and `setPreserveReceiveOrder(true)`
    on the STOMP endpoint registry. Do item 5 first: with receive order on, a blocked call
    also blocks that player's later messages.

- [ ] **17. Waiting on a variable loops without a pause**
  - Problem: when no variable condition matches, the script runs the state again at once, resending its
    screen and starting more metrics threads.
  - Reproduced: 229 messages to one phone in a second.
  - Fix: see item 3 in the wlcp-transpiler TODO. It needs a new blocking method here.

## Medium

From reading.

- [ ] **18. Starting two debug games at once leaves an extra one.** Both controllers check for an
  existing debug game and then start one, with no lock. Later lookups only use the first row found,
  so the other game is never replaced. Use one lock per user.
- [ ] **19. A failed V1 debug start is returned as a success next time.** The failed instance stays
  listed, so with `restart` false, `ControllerV1:100-107` returns its id. Fixed by item 1.
- [ ] **20. Stopping during a delay waits for the delay.** `Delay()` (`PlayerVMService:461`) sleeps for
  the whole time and ignores shutdown and reconnect. Use the queue from item 4 with a time-out.
- [ ] **21. A slow wlcp-api can hold up all players.** `userConnect` calls it on the shared WebSocket
  threads, for up to 60 seconds each.
- [ ] **22. Some metrics use the wrong id.** Inputs (`GameInstanceService:380`, `:395`, `:410`, `:425`,
  `:440`) and `NoState` (`PlayerVMService:194`) send the game instance id. Everything else sends
  the metrics log id.

## Noticed outside this review

- Inputs, connects and stops don't check who is calling. Anyone who can reach the server can send
  input for another player or stop any game by its id.
- `application.yaml` contains a bearer token that is committed to git. If it is real, replace it and
  load it from the environment.
