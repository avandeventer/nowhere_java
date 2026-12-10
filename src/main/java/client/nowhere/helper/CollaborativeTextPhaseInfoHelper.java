package client.nowhere.helper;

import java.util.List;
import java.util.stream.Collectors;

import client.nowhere.dao.CollaborativeTextDAO;
import client.nowhere.dao.GameSessionDAO;
import client.nowhere.model.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import static client.nowhere.model.GameState.*;

@Component
public class CollaborativeTextPhaseInfoHelper {

    private final GameSessionDAO gameSessionDAO;
    private final CollaborativeTextDAO collaborativeTextDAO;
    private final AdventureMapHelper adventureMapHelper;
    private final GameReadHelper gameReadHelper;

    @Autowired
    public CollaborativeTextPhaseInfoHelper(GameSessionDAO gameSessionDAO, CollaborativeTextDAO collaborativeTextDAO, AdventureMapHelper adventureMapHelper, GameReadHelper gameReadHelper) {
        this.gameSessionDAO = gameSessionDAO;
        this.collaborativeTextDAO = collaborativeTextDAO;
        this.adventureMapHelper = adventureMapHelper;
        this.gameReadHelper = gameReadHelper;
    }

    /**
     * Gets the phase information for collaborative text based on the current game state
     * @param gameCode The game code
     * @return CollaborativeTextPhaseInfo with phase question, instructions, mode, and mode instructions
     */
    public CollaborativeTextPhaseInfo getCollaborativeTextPhaseInfo(String gameCode) {
        GameSession gameSession = gameSessionDAO.getGame(gameCode);
        GameState gameState = gameSession.getGameState();
        GameSessionDisplay gameSessionDisplay = adventureMapHelper.getGameSessionDisplay(gameCode);
        String entityName = gameSessionDisplay.getEntity() != null && !gameSessionDisplay.getEntity().isEmpty() 
            ? gameSessionDisplay.getEntity() 
            : "the Entity";

        PhaseBaseInfo baseInfo = gameState.getPhaseBaseInfo(entityName, gameSession.getRoundNumber(), gameSessionDisplay, gameSession.getPlayersSortedByJoinedAt());
        PhaseType phaseType = determinePhaseType(gameState, baseInfo);

        CollaborativePhaseTypeInstructions collaborativeModeInstructions = getCollaborativeModeInstructions(
            baseInfo.collaborativeMode(), 
            phaseType, 
            gameState
        );

        Story storyToIterateOn = gameState == DEFINING_TRAITS_VOTING || gameState == DEFINING_TRAITS_WINNER
                ? buildDefiningTraitsStory(gameSession, gameSessionDisplay)
                : gameReadHelper.getCurrentEncounterStory(gameSession);

        List<TextSubmission> locationVotingSubmissions = null;
        if (gameState == GameState.LOCATION_VOTING || gameState == GameState.LOCATION_WINNING) {
            List<TextSubmission> locationSubmissions = getPhaseSubmissions(gameSession, LOCATION_VOTING);
            if (!locationSubmissions.isEmpty()) {
                // Rounds 0-1 show the first half of the pool. Round 2's phase already holds only the
                // second half (copied from round 1 by initializeLocationVoting), so it shows all of it.
                if (gameSession.getRoundNumber() < 2) {
                    locationVotingSubmissions = locationSubmissions.subList(0, (locationSubmissions.size() + 1) / 2);
                } else {
                    locationVotingSubmissions = locationSubmissions;
                }
            }
        }

        List<Player> activePlayers = null;
        List<Player> playersAtLocation = null;
        if (storyToIterateOn != null && storyToIterateOn.getLocation() != null
                && storyToIterateOn.getLocation().getId() != null
                && !storyToIterateOn.getLocation().getId().isEmpty()) {
            String locationId = storyToIterateOn.getLocation().getId();
            List<String> storyPlayerIds = storyToIterateOn.getPlayerIds();
            List<Player> allPlayers = gameSession.getPlayers();
            activePlayers = allPlayers.stream()
                    .filter(p -> storyPlayerIds.contains(p.getAuthorId()))
                    .collect(Collectors.toList());
            playersAtLocation = allPlayers.stream()
                    .filter(p -> locationId.equals(p.getSelectedLocationId()))
                    .collect(Collectors.toList());
        }

        String phaseInstructions = getPhaseInstructionsForMode(gameState, phaseType, baseInfo, activePlayers);

        return new CollaborativeTextPhaseInfo(
            gameState.getPhaseId(),
            baseInfo.phaseQuestion(),
            phaseInstructions,
            baseInfo.collaborativeMode(),
            collaborativeModeInstructions.phaseModeInstructions(),
            storyToIterateOn,
            phaseType,
            baseInfo.showGameBoard(),
            locationVotingSubmissions,
            activePlayers,
            playersAtLocation,
            collaborativeModeInstructions,
            PhasePaths.phasePath(gameSession, gameState.getPhaseId())
        );
    }

    /**
     * The central, never-persisted story every player sees during DEFINING_TRAITS_VOTING. Its
     * prompt comes from the adventure's ending description; each player's trait options arrive
     * separately through GET /voting. The empty Location (with an id) makes every player an
     * active player of the story, and keeps clients that read story.location from breaking.
     */
    static Story buildDefiningTraitsStory(GameSession gameSession, GameSessionDisplay gameSessionDisplay) {
        String endingDescription = gameSessionDisplay == null ? null : gameSessionDisplay.getEndingDescription();
        String prompt = endingDescription == null || endingDescription.isBlank()
                ? "Our journey nears its end. Look back on who you have become."
                : endingDescription.trim() + " As our journey nears its end, look back on who you have become.";

        Story story = new Story();
        story.setStoryId(DEFINING_TRAITS_VOTING.name());
        story.setGameCode(gameSession.getGameCode());
        story.setPrompt(prompt);
        story.setLocation(new Location(DEFINING_TRAITS_VOTING.name(), ""));
        story.setPlayerIds(gameSession.getPlayers() == null ? new java.util.ArrayList<>()
                : gameSession.getPlayers().stream().map(Player::getAuthorId).collect(Collectors.toList()));
        return story;
    }

    /**
     * Determines the phase type by checking which game state in PhaseBaseInfo matches the current game state
     */
    private PhaseType determinePhaseType(GameState gameState, PhaseBaseInfo baseInfo) {
        if (gameState == baseInfo.collaboratingState()) {
            return PhaseType.SUBMISSION;
        } else if (gameState == baseInfo.votingState()) {
            return PhaseType.VOTING;
        } else if (gameState == baseInfo.winningState()) {
            return PhaseType.WINNING;
        }
        // Default fallback
        return PhaseType.SUBMISSION;
    }

    /**
     * Gets phase instructions based on the phase type
     */
    private String getPhaseInstructionsForMode(GameState gameState, PhaseType phaseType, PhaseBaseInfo baseInfo, List<Player> activePlayers) {
        return switch (phaseType) {
            case SUBMISSION -> baseInfo.baseInstructions();
            case VOTING -> {
                if (gameState == GameState.LOCATION_VOTING) {
                    yield "Each of us must choose our own path. Choose which path you will take and maybe you will meet your friends along the way!";
                } else if (gameState == GameState.MAKE_CHOICE_VOTING || gameState == LOCATION_OPTION_MAKE_CHOICE_VOTING) {
                    if (activePlayers != null && !activePlayers.isEmpty()) {
                        yield "Your time has come. " +  activePlayers.getFirst().getDisplayName() + " should read the text below out loud and then choose the action they wish to take from their device.";
                    } else {
                        yield "Your time has come. Choose the action you wish to take from your device.";
                    }
                } else if (gameState == MAKE_PARTNER_CHOICE_VOTING) {
                    yield "There are other players here! Decide if you trust them enough to partner with them.";
                } else if (gameState == ACCEPT_PARTNER_CHOICE_VOTING) {
                    yield "Someone is being asked if they want to partner up. Look to your device and decide whether you accept.";
                } else if (gameState == DEFINING_TRAITS_VOTING) {
                    yield "Look to your device. Choose one of your traits and decide whether it defined your journey, or was the price you paid along the way.";
                } else {
                    yield "Set fate in motion. Rank the descriptions on your device starting with your favorite first.";
                }
            }
            case WINNING -> {
                if (gameState == GameState.WHAT_WILL_BECOME_OF_US_VOTE_WINNER) {
                    yield "The threads before us have now been sealed. Only our choices ahead can reveal them to us. Now we must build this place.";
                } else if (gameState == GameState.WHAT_ARE_WE_CAPABLE_OF_VOTE_WINNERS) {
                    yield "The winning submissions are...";
                } else if (gameState == GameState.HOW_DOES_THIS_RESOLVE_WINNERS){
                    yield "Now our heroes must make their choice. Choose from the options on your device and our resolution will be revealed.";
                } else if (gameState == GameState.WHAT_CAN_WE_TRY_WINNERS || gameState == GameState.WHAT_HAPPENS_HERE_WINNER) {
                    yield "The story so far...";
                } else if (gameState == GameState.SET_ENCOUNTERS_WINNERS) {
                    yield "These things have become part of this world";
                } else if (gameState == GameState.CAMPFIRE_WINNERS) {
                    yield "We talk long into the night...";
                } else if (gameState == GameState.ACCEPT_PARTNER_CHOICE_WINNER){
                    yield "Your partnership has been decided";
                } else {
                    if (activePlayers != null && !activePlayers.isEmpty()) {
                        yield activePlayers.getFirst().getDisplayName() + " should read the description on screen out loud!";
                    } else {
                        yield "The player whose turn it is should read their story out loud!";
                    }
                }
            }
        };
    }

    /**
     * Gets collaborative mode instructions, reusing logic based on collaborative mode and phase type
     */
    private CollaborativePhaseTypeInstructions getCollaborativeModeInstructions(
            CollaborativeMode collaborativeMode,
            PhaseType phaseType,
            GameState gameState
        ) {
        // For SUBMISSION phase, return mode-specific instructions
        if (phaseType == PhaseType.SUBMISSION) {
            if (collaborativeMode == CollaborativeMode.RAPID_FIRE) {
                return new CollaborativePhaseTypeInstructions(
                        "Submit as many ideas as you can from your device!",
                        "",
                        6
                );
            } else {
                int wordLimit = gameState == WRITE_EPILOGUES ? 50 : 30;
                String contributionPhaseInstruction =
                            "Players are adding to each other's submissions! Submit your writing to start using your player class ability on your friends' ideas!";
                // SHARE_TEXT mode
                if (gameState == GameState.WHAT_WILL_BECOME_OF_US) {
                    return new CollaborativePhaseTypeInstructions(
                            "Your friends will help, but each of us starts with a different prompt for this one!",
                            contributionPhaseInstruction,
                            wordLimit
                    );
                } else {
                    return new CollaborativePhaseTypeInstructions(
                            "Submit your text so that others can add to it! Don't worry about thinking too hard about what you say. Your friends will help!",
                            contributionPhaseInstruction,
                            wordLimit
                    );
                }
            }
        }

        // For VOTING and WINNING phases, return empty string (instructions are in phaseInstructions)
        return CollaborativePhaseTypeInstructions.empty();
    }

    private List<TextSubmission> getPhaseSubmissions(GameSession gameSession, GameState phaseId) {
        return collaborativeTextDAO.getSubmissions(PhasePaths.phasePath(gameSession, phaseId));
    }
}
