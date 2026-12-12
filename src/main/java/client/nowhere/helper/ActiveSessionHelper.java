package client.nowhere.helper;

import client.nowhere.dao.ActiveSessionDAO;
import client.nowhere.dao.GameSessionDAO;
import client.nowhere.model.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;

@Component
public class ActiveSessionHelper {

    private final ActiveSessionDAO activeSessionDAO;
    private final GameSessionDAO gameSessionDAO;
    private final GameStateTransitionHelper gameStateTransitionHelper;

    @Autowired
    public ActiveSessionHelper(ActiveSessionDAO activeSessionDAO, GameSessionDAO gameSessionDAO, GameStateTransitionHelper gameStateTransitionHelper) {
        this.activeSessionDAO = activeSessionDAO;
        this.gameSessionDAO = gameSessionDAO;
        this.gameStateTransitionHelper = gameStateTransitionHelper;
    }

    public ActivePlayerSession update(ActivePlayerSession activeSession) {
        if (activeSession.isSetNextPlayerTurn() && !activeSession.getPlayerId().isEmpty()) {
            activeSession = nextPlayerTurn(activeSession.getGameCode(), activeSession.getPlayerId());
        }
        return this.activeSessionDAO.updateActivePlayerSession(activeSession.getGameCode(), activeSession);
    }

    public void update(String gameCode, GameState gamePhase, String authorId, boolean isDone) {
        update(gameCode, gamePhase, List.of(authorId), isDone);
    }

    /**
     * Marks several players done in one write. If that finishes the phase, starts the transition in
     * the background (GameStateTransitionHelper) and returns without waiting for it.
     */
    public void update(String gameCode, GameState gamePhase, Collection<String> authorIds, boolean isDone) {
        if (authorIds.isEmpty()) {
            return;
        }
        boolean gameProgressionNeeded = this.activeSessionDAO.updateActiveGameStateSession(gameCode, gamePhase, authorIds, isDone);

        if (gameProgressionNeeded && !gamePhase.equals(GameState.INIT)) {
            this.gameStateTransitionHelper.allPlayersDone(gameCode, gamePhase);
        }
    }

    /** update(..., true) for a caller that has just read the game in gamePhase; see ActiveSessionDAO.markPlayersDoneInCheckedState. */
    public void markDoneInCheckedState(String gameCode, GameState gamePhase, Collection<String> authorIds) {
        if (authorIds.isEmpty()) {
            return;
        }
        boolean gameProgressionNeeded = this.activeSessionDAO.markPlayersDoneInCheckedState(gameCode, gamePhase, authorIds);
        if (gameProgressionNeeded && !gamePhase.equals(GameState.INIT)) {
            this.gameStateTransitionHelper.allPlayersDone(gameCode, gamePhase);
        }
    }

    /** Marks authorId ready to write; once every player is ready, starts the write timer (startTimer). */
    public void markPlayerReadyToWrite(String gameCode, GameState gamePhase, String authorId) {
        boolean areAllPlayerReadyToWrite = this.activeSessionDAO.markPlayerReadyToWrite(gameCode, gamePhase, authorId);
        if (areAllPlayerReadyToWrite) {
            this.activeSessionDAO.setStartTimer(gameCode);
        }
    }

    public ActivePlayerSession nextPlayerTurn(String gameCode, String currentTurnPlayerId) {
        GameSession gameSession = gameSessionDAO.getGame(gameCode);
        ActivePlayerSession activePlayerSession = gameSession.getActivePlayerSession();
        activePlayerSession.setGameCode(gameCode);

        if (
            !activePlayerSession.getPlayerId().equals(currentTurnPlayerId)
        ) {
            return activePlayerSession;
        }

        activePlayerSession.getIsPlayerDoneWithTurn().put(currentTurnPlayerId, true);

        if (activePlayerSession.getIsPlayerDoneWithTurn().values().stream().allMatch(doneWithTurn -> doneWithTurn)) {
            activePlayerSession.resetPlayerDoneWithTurn(gameSession.getPlayers());
        }

        List<Player> playersInCurrentTurnOrder = getPlayersInCurrentTurnOrder(gameSession, currentTurnPlayerId);

        for (Player nextPlayer : playersInCurrentTurnOrder) {
            String nextPlayerId = nextPlayer.getAuthorId();

            boolean turnDone = activePlayerSession.getIsPlayerDoneWithTurn().get(nextPlayerId);

            if (!turnDone) {
                activePlayerSession.resetActivePlayerSession();
                activePlayerSession.setPlayerId(nextPlayerId);
                activePlayerSession.setSetNextPlayerTurn(false);
                break;
            }
        }

        return activePlayerSession;
    }

    public ActivePlayerSession setFirstPlayerTurn(String gameCode) {
        GameSession gameSession = this.gameSessionDAO.getGame(gameCode);
        ActivePlayerSession activePlayerSession = gameSession.getActivePlayerSession();
        activePlayerSession.setGameCode(gameCode);

        String firstPlayerTurnId = gameSession.getPlayers().stream()
                .min(Comparator.comparing(Player::getJoinedAt)).get().getAuthorId();
        activePlayerSession.setPlayerId(firstPlayerTurnId);
        activePlayerSession.setGameCode(gameCode);
        activePlayerSession.setSetNextPlayerTurn(false);
        return activeSessionDAO.updateActivePlayerSession(gameCode, activePlayerSession);
    }

    private List<Player> getPlayersInCurrentTurnOrder(GameSession gameSession, String currentTurnPlayerId) {
        List<Player> playersInTurnOrder = new ArrayList<>(gameSession.getPlayers());
        playersInTurnOrder.sort(Comparator.comparing(Player::getJoinedAt));

        int currentIndex = getCurrentPlayerIndex(currentTurnPlayerId, playersInTurnOrder);
        int totalPlayers = playersInTurnOrder.size();

        List<Player> rotatedList = new ArrayList<>();
        for (int i = 1; i < totalPlayers; i++) {
            //Modulus sets nextIndex to the person next in the turn order instead of the literal index
            int nextIndex = (currentIndex + i) % totalPlayers;
            rotatedList.add(playersInTurnOrder.get(nextIndex));
        }
        return rotatedList;
    }

    private int getCurrentPlayerIndex(String currentTurnPlayerId, List<Player> playersInTurnOrder) {
        int currentIndex = -1;
            for (int i = 0; i < playersInTurnOrder.size(); i++) {
                if (playersInTurnOrder.get(i).getAuthorId().equals(currentTurnPlayerId)) {
                    currentIndex = i;
                    break;
                }
            }

        if (currentIndex == -1) {
            throw new IllegalStateException("Current player not found in turn order.");
        }

        return currentIndex;
    }
}
