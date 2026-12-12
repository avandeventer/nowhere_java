package client.nowhere.helper;

import client.nowhere.dao.ActiveSessionDAO;
import client.nowhere.dao.GameSessionDAO;
import client.nowhere.model.ActivePlayerSession;
import client.nowhere.model.GameState;
import client.nowhere.model.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ActiveSessionHelperTest {

    private static final String GAME_CODE = "GAME12";

    private ActiveSessionDAO activeSessionDAO;
    private ActiveSessionHelper helper;

    @BeforeEach
    void setUp() {
        activeSessionDAO = mock(ActiveSessionDAO.class);
        helper = new ActiveSessionHelper(activeSessionDAO, mock(GameSessionDAO.class), mock(GameStateTransitionHelper.class));
    }

    @Test
    void theLastPlayerReadyToWrite_startsTheTimer() {
        when(activeSessionDAO.markPlayerReadyToWrite(GAME_CODE, GameState.WHAT_HAPPENS_HERE, "B")).thenReturn(true);

        helper.markPlayerReadyToWrite(GAME_CODE, GameState.WHAT_HAPPENS_HERE, "B");

        verify(activeSessionDAO).setStartTimer(GAME_CODE);
    }

    @Test
    void aPlayerReadyWhileOthersAreNot_doesNotStartTheTimer() {
        when(activeSessionDAO.markPlayerReadyToWrite(GAME_CODE, GameState.WHAT_HAPPENS_HERE, "A")).thenReturn(false);

        helper.markPlayerReadyToWrite(GAME_CODE, GameState.WHAT_HAPPENS_HERE, "A");

        verify(activeSessionDAO, never()).setStartTimer(any());
    }

    @Test
    void resetPlayerReadyToWrite_setsEveryPlayerNotReady() {
        ActivePlayerSession session = new ActivePlayerSession();
        session.setIsPlayerReadyToWrite(new HashMap<>(Map.of("A", true, "gone", true)));

        session.resetPlayerReadyToWrite(List.of(player("A"), player("B")));

        assertEquals(Map.of("A", false, "B", false), session.getIsPlayerReadyToWrite());
        assertFalse(session.areAllPlayersReadyToWrite(List.of(player("A"), player("B"))));
    }

    private static Player player(String authorId) {
        Player player = new Player();
        player.setAuthorId(authorId);
        return player;
    }
}
