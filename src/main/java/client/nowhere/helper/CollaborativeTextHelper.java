package client.nowhere.helper;

import java.util.*;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import client.nowhere.dao.*;
import client.nowhere.exception.GameStateException;
import client.nowhere.model.*;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.google.cloud.Timestamp;

import client.nowhere.exception.ValidationException;

import static client.nowhere.model.GameState.*;

@Component
public class CollaborativeTextHelper {

    private final GameSessionDAO gameSessionDAO;
    private final CollaborativeTextDAO collaborativeTextDAO;
    private final AdventureMapDAO adventureMapDAO;
    private final AdventureMapHelper adventureMapHelper;
    private final StoryDAO storyDAO;
    private final FeatureFlagHelper featureFlagHelper;
    private final OutcomeTypeHelper outcomeTypeHelper;
    private final ActiveSessionDAO activeSessionDAO;
    private final EndingDAO endingDAO;
    private final GameReadHelper gameReadHelper;

    @Autowired
    public CollaborativeTextHelper(GameSessionDAO gameSessionDAO, CollaborativeTextDAO collaborativeTextDAO, AdventureMapDAO adventureMapDAO, AdventureMapHelper adventureMapHelper, StoryDAO storyDAO, FeatureFlagHelper featureFlagHelper, OutcomeTypeHelper outcomeTypeHelper, ActiveSessionDAO activeSessionDAO, EndingDAO endingDAO, GameReadHelper gameReadHelper) {
        this.gameSessionDAO = gameSessionDAO;
        this.collaborativeTextDAO = collaborativeTextDAO;
        this.adventureMapDAO = adventureMapDAO;
        this.adventureMapHelper = adventureMapHelper;
        this.storyDAO = storyDAO;
        this.featureFlagHelper = featureFlagHelper;
        this.outcomeTypeHelper = outcomeTypeHelper;
        this.activeSessionDAO = activeSessionDAO;
        this.endingDAO = endingDAO;
        this.gameReadHelper = gameReadHelper;
    }

    // ===== PUBLIC API METHODS =====

    /**
     * Unified method for text submissions - creates new submission or branches from existing one
     * Uses atomic Firestore transactions to prevent race conditions
     * @param gameCode The game code
     * @param textAddition The text addition (required)
     * @return The updated collaborative text phase
     */
    public CollaborativeTextPhase submitTextAddition(String gameCode, TextAddition textAddition) {
        if (textAddition == null) {
            throw new ValidationException("Text addition cannot be null");
        }
        if (textAddition.getAuthorId() == null || textAddition.getAuthorId().trim().isEmpty()) {
            throw new ValidationException("Author ID cannot be null or empty");
        }
        if (textAddition.getAddedText() == null || (textAddition.getAddedText().trim().isEmpty() && textAddition.getRepercussion().getRepercussionSubmission().isEmpty())) {
            throw new ValidationException("Added text cannot be null or empty");
        }

        GameSession gameSession = gameSessionDAO.getGame(gameCode);
        GameState phaseIdState = gameSession.getGameState().getPhaseId();
        if (phaseIdState == null) {
            throw new ValidationException("Current game state does not support collaborative text: " + gameSession.getGameState());
        }
        String phasePath = PhasePaths.phasePath(gameSession, phaseIdState);

        boolean isBranch = textAddition.getSubmissionId() != null && !textAddition.getSubmissionId().trim().isEmpty();
        TextSubmission newSubmission = isBranch
                ? createBranchedSubmission(textAddition, phasePath)
                : createNewSubmission(textAddition, gameSession);

        collaborativeTextDAO.createSubmission(phasePath, newSubmission);
        if (!isBranch) {
            // The player client reads this to know the player already submitted (e.g. after a reload)
            activeSessionDAO.markSubmitted(gameCode,
                    ActiveGameStateSession.submissionKey(phaseIdState, gameSession.getRoundNumber()),
                    textAddition.getAuthorId());
        }

        // The player client ignores this response (it follows submissions through Firestore); the
        // integration harness reads the new submission's id from it. Nothing is re-read.
        CollaborativeTextPhase response = new CollaborativeTextPhase();
        response.setPhaseId(phaseIdState.name());
        response.setSubmissions(List.of(newSubmission));
        return response;
    }

    public CollaborativeTextPhase getCollaborativeTextPhase(String gameCode) {
        GameSession gameSession = gameSessionDAO.getGame(gameCode);
        GameState phaseIdState = gameSession.getGameState().getPhaseId();
        if (phaseIdState == null) {
            throw new ValidationException("Current game state does not support collaborative text: " + gameSession.getGameState());
        }

        // Empty (not an error) when nobody has submitted yet - the player client calls this on load.
        return loadPhase(gameSession, phaseIdState);
    }

    /**
     * Loads a phase's submissions plus the votes for the current vote (see PhasePaths).
     * Never null: a phase nobody has written to yet comes back empty.
     */
    public CollaborativeTextPhase loadPhase(GameSession gameSession, GameState phaseId) {
        return collaborativeTextDAO.loadPhase(
                PhasePaths.phasePath(gameSession, phaseId),
                phaseId.name(),
                PhasePaths.voteScope(gameSession));
    }

    private List<TextSubmission> getPhaseSubmissions(GameSession gameSession, GameState phaseId) {
        return collaborativeTextDAO.getSubmissions(PhasePaths.phasePath(gameSession, phaseId));
    }

    private Map<String, List<PlayerVote>> getPhaseVotes(GameSession gameSession, GameState phaseId) {
        return collaborativeTextDAO.getVotes(
                PhasePaths.phasePath(gameSession, phaseId),
                PhasePaths.voteScope(gameSession));
    }

    private void putPhaseSubmissions(GameSession gameSession, GameState phaseId, List<TextSubmission> submissions) {
        collaborativeTextDAO.putSubmissions(PhasePaths.phasePath(gameSession, phaseId), submissions);
    }

    public List<TextSubmission> calculateWinningSubmission(String gameCode) {
        GameSession gameSession = gameReadHelper.getFullGame(gameCode);
        return calculateWinningSubmission(gameSession);
    }

    public List<TextSubmission> getWinningSubmissions(String gameCode) {
        GameSession gameSession = gameSessionDAO.getGame(gameCode);
        GameState phaseIdState = gameSession.getGameState().getPhaseId();
        if (phaseIdState == null) {
            throw new ValidationException("Current game state does not support collaborative text: " + gameSession.getGameState());
        }

        CollaborativeTextPhase phase = loadPhase(gameSession, phaseIdState);
        return getWinningSubmissions(phaseIdState, phase, gameSession, () -> gameReadHelper.getCurrentEncounterStory(gameSession));
    }

    public List<TextSubmission> calculateWinningSubmission(GameSession gameSession) {
        GameState phaseIdState = gameSession.getGameState().getPhaseId();
        if (phaseIdState == null) {
            throw new ValidationException("Current game state does not support collaborative text: " + gameSession.getGameState());
        }

        CollaborativeTextPhase phase = loadPhase(gameSession, phaseIdState);
        List<TextSubmission> winningSubmissions = getWinningSubmissions(phaseIdState, phase, gameSession, gameSession::getStoryAtCurrentPlayerCoordinates);

        // Store the winning submissions in GameSessionDisplay
        if (!winningSubmissions.isEmpty()) {
            updateGameSessionWithWinningSubmissions(gameSession, phaseIdState, winningSubmissions);
        }

        return winningSubmissions;
    }

    // currentStory is only read for MAKE_OUTCOME_CHOICE_VOTING, whose candidates are the current story's forks
    private List<TextSubmission> getWinningSubmissions(GameState phaseId, CollaborativeTextPhase phase, GameSession gameSession, Supplier<Story> currentStory) {
        switch (phaseId) {
            case GameState.MAKE_CHOICE_VOTING, MAKE_OUTCOME_CHOICE_VOTING, GameState.LOCATION_OPTION_MAKE_CHOICE_VOTING, GameState.MAKE_PARTNER_CHOICE_VOTING, ACCEPT_PARTNER_CHOICE_VOTING -> {
                return calculateWinnersFromVotes(phase, gameSession.getGameState(), currentStory);
            }
            case GameState.HOW_DOES_THIS_RESOLVE, HOW_DOES_THIS_RESOLVE_AGAIN -> {
                return phase.getSubmissionsWithoutParentSubmissions();
            }
            case GameState.LOCATION_VOTING, GameState.DEFINING_TRAITS_VOTING -> {
                // Each player's selection is their own winner — return all submissions
                return new ArrayList<>(phase.getSubmissions());
            }
            default -> {
                return calculateWinnersFromAdditions(phase, gameSession.getGameState(), featureFlagHelper.getFlagValue("locationVoting"));
            }
        }
    }

    public List<TextSubmission> getAvailableSubmissionsForPlayer(String gameCode, String playerId, int requestedCount, String outcomeTypeId, boolean showNewSubmissions) {
        GameSession gameSession = gameSessionDAO.getGame(gameCode);
        GameState phaseIdState = gameSession.getGameState().getPhaseId();
        if (phaseIdState == null) {
            throw new ValidationException("Current game state does not support collaborative text: " + gameSession.getGameState());
        }

        String phasePath = PhasePaths.phasePath(gameSession, phaseIdState);

        // Submissions about the player's own stories aren't shown to them; only the ids are needed
        List<String> excludeOutcomeTypeIds = new ArrayList<>(storyDAO.getStoryIdsForPlayer(
                gameCode, playerId, gameSession.getRoundNumber() == null ? 0 : gameSession.getRoundNumber()));
        excludeOutcomeTypeIds.add(playerId);

        CollaborativeTextPhase phase = collaborativeTextDAO.loadPhaseWithViews(phasePath, phaseIdState.name());
        if (phase.getSubmissions().isEmpty()) {
            return new ArrayList<>();
        }

        // Clear all existing views for this player before recording new ones
        if (!showNewSubmissions) {
            phase.clearViewsForPlayer(playerId);
        }

        List<TextSubmission> availableSubmissions = phase.getAvailableSubmissionsForPlayer(playerId, excludeOutcomeTypeIds).stream()
                .sorted(Comparator
                        .comparingInt((TextSubmission s) ->
                                phase.getSubmissionViews().getOrDefault(s.getSubmissionId(), new ArrayList<>()).size())
                        .thenComparing(TextSubmission::getCreatedAt, Comparator.nullsLast(Comparator.reverseOrder())))
                .limit(requestedCount)
                .toList();

        for (TextSubmission submission : availableSubmissions) {
            phase.recordSubmissionView(submission.getSubmissionId(), playerId);
        }

        // Only this player's views doc is written, so players never contend with each other here.
        // The 2-viewer limit is soft: two players asking at the same instant can both get a submission.
        List<String> playerViews = phase.getSubmissionViews().entrySet().stream()
                .filter(entry -> entry.getValue().contains(playerId))
                .map(Map.Entry::getKey)
                .toList();
        collaborativeTextDAO.putViews(phasePath, playerId, playerViews);

        return availableSubmissions;
    }


    // ===== SUBMISSION CREATION LOGIC =====

    /**
     * Creates a new submission with empty originalText
     */
    private TextSubmission createNewSubmission(TextAddition textAddition, GameSession gameSession) {
        String newSubmissionId = UUID.randomUUID().toString();

        TextSubmission newSubmission = new TextSubmission();
        newSubmission.setSubmissionId(newSubmissionId);
        newSubmission.setAuthorId(textAddition.getAuthorId());
        newSubmission.setOriginalText(""); // Empty as requested
        newSubmission.setCurrentText(textAddition.getAddedText());
        newSubmission.setCreatedAt(Timestamp.now());
        newSubmission.setLastModified(Timestamp.now());

        // Add the text addition to the new submission
        newSubmission.addTextAddition(textAddition);

        // Assign outcome type for WHAT_WILL_BECOME_OF_US phase
        // Use outcomeType from TextAddition if provided, otherwise calculate based on player order
        if (gameSession.getGameState() == GameState.WHAT_WILL_BECOME_OF_US) {
            String outcomeType = textAddition.getOutcomeType();
            newSubmission.setOutcomeType(outcomeType);
        }
        
        String outcomeType = textAddition.getOutcomeType();
        if (outcomeType != null && !outcomeType.isEmpty()) {
            newSubmission.setOutcomeType(outcomeType);
        }

        if (textAddition.getOutcomeTypeWithLabel() != null
            && !textAddition.getOutcomeTypeWithLabel().getLabel().trim().isEmpty()
            && !textAddition.getOutcomeTypeWithLabel().getId().isEmpty()
        ) {
            newSubmission.setOutcomeTypeWithLabel(textAddition.getOutcomeTypeWithLabel());
            
            // If outcomeTypeWithLabel has subTypes, use the first subType's id as outcomeType
            // Otherwise, use the parent id
            if (textAddition.getOutcomeTypeWithLabel().getSubTypes() != null
                    && !textAddition.getOutcomeTypeWithLabel().getSubTypes().isEmpty()) {
                OutcomeType firstSubType = textAddition.getOutcomeTypeWithLabel().getSubTypes().getFirst();
                if (firstSubType != null && firstSubType.getId() != null && !firstSubType.getId().isEmpty()) {
                    newSubmission.setOutcomeType(firstSubType.getId());
                } else {
                    newSubmission.setOutcomeType(textAddition.getOutcomeTypeWithLabel().getId());
                }
            } else {
                newSubmission.setOutcomeType(textAddition.getOutcomeTypeWithLabel().getId());
            }
        }

        return newSubmission;
    }

    /**
     * Creates a new submission that branches from an existing parent submission
     * The new submission contains the parent's current text plus the new addition
     */
    private TextSubmission createBranchedSubmission(TextAddition textAddition, String phasePath) {
        // Point read of just the parent submission
        TextSubmission parentSubmission = collaborativeTextDAO.getSubmission(phasePath, textAddition.getSubmissionId());
        if (parentSubmission == null) {
            throw new ValidationException("Parent submission not found: " + textAddition.getSubmissionId());
        }

        // Create new submission ID
        String newSubmissionId = UUID.randomUUID().toString();

        // Create new submission with parent's current text + new addition
        String newCurrentText = parentSubmission.getCurrentText() + " " + textAddition.getAddedText();

        TextSubmission newSubmission = new TextSubmission();
        newSubmission.setSubmissionId(newSubmissionId);
        newSubmission.setAuthorId(textAddition.getAuthorId()); // Use the new author's ID
        newSubmission.setOriginalText(parentSubmission.getCurrentText()); // Base text from parent
        newSubmission.setCurrentText(newCurrentText);
        newSubmission.setCreatedAt(Timestamp.now());
        newSubmission.setLastModified(Timestamp.now());

        // Add the new addition to the new submission
        newSubmission.setAdditions(parentSubmission.getAdditions());
        newSubmission.addTextAddition(textAddition);

        // Preserve the parent's outcome type if it exists
        if (parentSubmission.getOutcomeType() != null && !parentSubmission.getOutcomeType().trim().isEmpty()) {
            newSubmission.setOutcomeType(parentSubmission.getOutcomeType());
        }

        if (parentSubmission.getOutcomeTypeWithLabel() != null
            && !parentSubmission.getOutcomeTypeWithLabel().getLabel().trim().isEmpty()
        ) {
            newSubmission.setOutcomeTypeWithLabel(parentSubmission.getOutcomeTypeWithLabel());
        }

        return newSubmission;
    }

    // ===== GENERALIZED VALIDATION METHODS =====

    // The game with every story and its map, for code that uses them (see GameReadHelper)
    private GameSession getGameSession(String gameCode) {
        GameSession gameSession = gameReadHelper.getFullGame(gameCode);
        if (gameSession == null) {
            throw new ValidationException("Game session not found: " + gameCode);
        }
        return gameSession;
    }

    /**
     * Gets the outcome type assigned to a player based on their order in the game (joinedAt)
     * Only returns an outcome type for phases that require filtering by outcome type.
     * - WHAT_WILL_BECOME_OF_US: Returns outcome type (success, neutral, or failure)
     * - HOW_DOES_THIS_RESOLVE: Returns outcome type (optionId)
     * - Other phases: Returns null (no filtering needed)
     * @param gameCode The game code
     * @param playerId The player's ID
     * @return The assigned outcome type, or null if not applicable for the current phase
     */
    public OutcomeType getOutcomeTypeForPlayer(String gameCode, String playerId) {
        GameSession gameSession = gameSessionDAO.getGame(gameCode);
        GameState currentState = gameSession.getGameState();
        GameState phaseIdState = currentState.getPhaseId();

        if (phaseIdState == GameState.WHAT_WILL_BECOME_OF_US) {
            return assignOutcomeTypeToPlayer(gameSession, playerId);
        } else if (phaseIdState == GameState.HOW_DOES_THIS_RESOLVE) {
            return assignOptionTextToPlayer(gameSession, playerId);
        }
        
        return null;
    }

    /**
     * Assigns an optionId to a player based on their order in the game (joinedAt)
     * Players are sorted by joinedAt, then assigned optionIds in a round-robin fashion
     * based on the available options in the Story at player coordinates
     * @param gameSession The game session
     * @param playerId The player's ID
     * @return The assigned optionId
     */
    private OutcomeType assignOptionTextToPlayer(GameSession gameSession, String playerId) {
        // Get the story at current encounter
        Story story = gameReadHelper.getCurrentEncounterStory(gameSession);
        if (story == null) {
            throw new ValidationException("Story not found at player coordinates");
        }
        List<Option> options = story.getOptions();
        if (options == null || options.isEmpty()) {
            throw new ValidationException("No options found in story");
        }

        // Sort players by joinedAt timestamp
        List<Player> sortedPlayers = gameSession.getPlayers().stream()
                .filter(player -> player.getJoinedAt() != null)
                .sorted(Comparator.comparing(Player::getJoinedAt))
                .toList();

        // Find the player's index in the sorted list
        int playerIndex = -1;
        for (int i = 0; i < sortedPlayers.size(); i++) {
            if (sortedPlayers.get(i).getAuthorId().equals(playerId)) {
                playerIndex = i;
                break;
            }
        }

        if (playerIndex == -1) {
            throw new ValidationException("Player not found in game session: " + playerId);
        }

        // Assign optionId based on index modulo number of options
        int optionIndex = playerIndex % options.size();

        return new OutcomeType(
                options.get(optionIndex).getOptionId(),
                options.get(optionIndex).getOptionText()
        );
    }

    /**
     * Assigns an outcome type to a player based on their order in the game (joinedAt)
     * Players are sorted by joinedAt, then assigned outcome types in a round-robin fashion:
     * index % 3 = 0 -> "success"
     * index % 3 = 1 -> "neutral"
     * index % 3 = 2 -> "failure"
     * @param gameSession The game session
     * @param playerId The player's ID
     * @return The assigned outcome type with label message
     */
    private OutcomeType assignOutcomeTypeToPlayer(GameSession gameSession, String playerId) {
        if (gameSession.getPlayers() == null || gameSession.getPlayers().isEmpty()) {
            throw new ValidationException("No players found in game session");
        }

        // Sort players by joinedAt timestamp
        List<Player> sortedPlayers = gameSession.getPlayers().stream()
                .filter(player -> player.getJoinedAt() != null)
                .sorted(Comparator.comparing(Player::getJoinedAt))
                .toList();

        // Find the player's index in the sorted list
        int playerIndex = -1;
        for (int i = 0; i < sortedPlayers.size(); i++) {
            if (sortedPlayers.get(i).getAuthorId().equals(playerId)) {
                playerIndex = i;
                break;
            }
        }

        if (playerIndex == -1) {
            throw new ValidationException("Player not found in game session: " + playerId);
        }

        // Get entity name from GameSessionDisplay
        String entityName = "the Entity";
        try {
            GameSessionDisplay display = adventureMapHelper.getGameSessionDisplay(gameSession.getGameCode());
            if (display.getEntity() != null && !display.getEntity().isEmpty()) {
                entityName = display.getEntity();
            }
        } catch (Exception e) {
            System.err.println("Failed to get entity name from GameSessionDisplay: " + e.getMessage());
        }

        // Assign outcome type based on index modulo 3
        int outcomeIndex = playerIndex % 3;
        return switch (outcomeIndex) {
            case 0 -> new OutcomeType("success", "What will happen if we impress " + entityName + " and survive?");
            case 1 -> new OutcomeType("neutral", "What will happen if we are fractured and fail in the final confrontation with " + entityName + "?");
            case 2 -> new OutcomeType("failure", "What will happen if we rise and destroy " + entityName + "?");
            default -> new OutcomeType("neutral", "What will happen if we are fractured and fail in the final confrontation with " + entityName + "?"); // Should never reach here, but provide a default
        };
    }

    /**
     * Calculates winners based on number of additions (streamlined mode).
     * For phases with outcomeTypes, ranks by most submissions per outcomeType.
     */
    private List<TextSubmission> calculateWinnersFromAdditions(CollaborativeTextPhase phase, GameState gameState, boolean locationVoting) {
        for (TextSubmission submission : phase.getSubmissions()) {
            int additionCount = submission.getAdditions() != null ? submission.getAdditions().size() : 0;
            submission.setAverageRanking(additionCount);
        }

        // Comparator is ascending (lower values first, higher values last)
        // For additions: higher = better, so we use .max() to find highest, then sort descending
        Comparator<TextSubmission> rankingComparator = Comparator
                .comparingDouble(TextSubmission::getAverageRanking);

        if (gameState.getPhaseId() == WHAT_HAPPENS_HERE) {
            // Rank by most submissions PER outcomeType

            List<String> uniqueOutcomeTypes = new ArrayList<>();
            if (locationVoting) {
                uniqueOutcomeTypes = phase.getSubmissions().stream()
                        .filter(textSubmission -> textSubmission.getOutcomeTypeWithLabel() != null
                                && textSubmission.getOutcomeTypeWithLabel().getSubTypes() != null
                                && !textSubmission.getOutcomeTypeWithLabel().getSubTypes().isEmpty())
                        .map(textSubmission -> textSubmission.getOutcomeTypeWithLabel().getSubTypes().get(0).getId())
                        .filter(id -> id != null && !id.isEmpty())
                        .distinct()
                        .toList();
            } else {
                uniqueOutcomeTypes = phase.getSubmissions().stream()
                        .map(textSubmission -> textSubmission.getOutcomeTypeWithLabel().getId())
                        .filter(outcomeType -> outcomeType != null && !outcomeType.isEmpty())
                        .distinct()
                        .toList();
            }

            // For each outcomeType, find the submission with most additions
            // .max() with ascending comparator returns the highest value
            List<TextSubmission> winners = new ArrayList<>();
            for (String outcomeType : uniqueOutcomeTypes) {
                TextSubmission winner = phase.getSubmissions().stream()
                        .filter(submission -> {
                            if (locationVoting) {
                                OutcomeType parent = submission.getOutcomeTypeWithLabel();
                                return parent != null
                                        && parent.getSubTypes() != null
                                        && !parent.getSubTypes().isEmpty()
                                        && outcomeType.equals(parent.getSubTypes().getFirst().getId());
                            }
                            return outcomeType.equals(submission.getOutcomeType());
                        })
                        .max(rankingComparator)
                        .orElse(null);
                if (winner != null) {
                    winners.add(winner);
                }
            }

            // Sort descending so highest additions come first
            return winners.stream().sorted(rankingComparator.reversed()).toList();
        } else {
            // Filter out submissions that have been iterated on (referenced in other submissions' additions)
            List<TextSubmission> submissionsWithoutParents = phase.getSubmissionsWithoutParentSubmissions();
            
            // Sort descending so highest additions come first
            return submissionsWithoutParents.stream()
                    .sorted(rankingComparator.reversed())
                    .toList();
        }
    }

    private List<TextSubmission> calculateWinnersFromVotes(CollaborativeTextPhase phase, GameState gameState, Supplier<Story> currentStory) {
        List<TextSubmission> submissions = phase.getSubmissions();
        if (gameState.getPhaseId() == GameState.MAKE_OUTCOME_CHOICE_VOTING) {
            Story story = currentStory.get();
            submissions = story.getSelectedOption().getOutcomeForks().stream().map(OutcomeFork::getTextSubmission).toList();
        }
        for (TextSubmission submission : submissions) {
            List<PlayerVote> votesForSubmission = phase.getPlayerVotes().values().stream()
                .flatMap(List::stream)
                .filter(vote -> vote.getSubmissionId().equals(submission.getSubmissionId()))
                .toList();

            int numberOfVotes = votesForSubmission.size();
            submission.setTotalVotes(numberOfVotes);

            // Calculate total points: Rank 1 = 5 points, Rank 2 = 4, Rank 3 = 3, Rank 4 = 2, Rank 5+ = 1
            int totalPoints = votesForSubmission.stream()
                    .mapToInt(vote -> {
                        int rank = vote.getRanking();
                        if (rank <= 1) return 5;
                        if (rank == 2) return 4;
                        if (rank == 3) return 3;
                        if (rank == 4) return 2;
                        return 1; // Rank 5 or higher
                    })
                    .sum();

            submission.setAverageRanking(totalPoints);
        }

        List<TextSubmission> submissionsWithVotes = submissions.stream()
            .filter(submission -> submission.getTotalVotes() > 0)
            .toList();

        // Sort in descending order (higher points = better)
        Comparator<TextSubmission> rankingComparator = Comparator
                .comparingDouble(TextSubmission::getAverageRanking)
                .reversed();

        if (gameState == GameState.SET_ENCOUNTERS_WINNERS) {
            return submissionsWithVotes.stream()
                .sorted(rankingComparator)
                .toList();
        } else if (gameState == GameState.WHAT_CAN_WE_TRY_WINNERS) {
            return submissionsWithVotes.stream()
                .sorted(rankingComparator)
                .limit(2)
                .toList();
        } else if (gameState == GameState.WHAT_ARE_WE_CAPABLE_OF_VOTE_WINNERS) {
            return submissionsWithVotes.stream()
                .sorted(rankingComparator)
                .limit(6)
                .toList();
        } else if (gameState == GameState.WHAT_WILL_BECOME_OF_US_VOTE_WINNER
                || gameState == GameState.HOW_DOES_THIS_RESOLVE_WINNERS
                || gameState == GameState.HOW_DOES_THIS_RESOLVE_WINNERS_AGAIN
        ) {
            List<String> uniqueOutcomeTypes = submissionsWithVotes.stream()
                    .map(TextSubmission::getOutcomeType)
                    .filter(outcomeType -> outcomeType != null && !outcomeType.isEmpty())
                    .distinct()
                    .toList();

            List<TextSubmission> winners = new ArrayList<>();
            for (String outcomeType : uniqueOutcomeTypes) {
                TextSubmission winner = submissionsWithVotes.stream()
                        .filter(submission -> outcomeType.equals(submission.getOutcomeType()))
                        .min(rankingComparator)
                        .orElse(null);
                if (winner != null) {
                    winners.add(winner);
                }
            }
            return winners;
        } else {
            // For other phases return the single best submission
            TextSubmission winner = submissionsWithVotes.stream()
                .min(rankingComparator)
                .orElse(null);

            return winner != null ? List.of(winner) : List.of();
        }
    }

    /**
     * Updates the GameSessionDisplay with the winning submission for the given phase
     */
    private void updateGameSessionWithWinningSubmissions(GameSession gameSession, GameState phaseId, List<TextSubmission> winningSubmissions) {
        try {
            String gameCode = gameSession.getGameCode();
            GameSessionDisplay display = adventureMapDAO.getGameSessionDisplay(gameCode);
            if (display == null) {
                display = new GameSessionDisplay();
            }

            // Update the appropriate field based on the phase
            switch (phaseId) {
                case GameState.WHERE_ARE_WE -> {
                    if (!winningSubmissions.isEmpty()) {
                        TextSubmission winningSubmission = winningSubmissions.getFirst();
                        display.setMapDescription(winningSubmission.getCurrentText());
                        display.setWhereAreWeSubmission(winningSubmission);
                    }
                }
                case GameState.WHAT_DO_WE_FEAR -> {
                    if (!winningSubmissions.isEmpty()) {
                        // Create a PlayerStat entry for WHAT_DO_WE_FEAR
                        createPlayerStatForFearPhase(gameCode, winningSubmissions.getFirst());
                        display.setEntity(winningSubmissions.getFirst().getCurrentText());
                        System.out.println("WHAT_DO_WE_FEAR winning submission: " + winningSubmissions.getFirst().getCurrentText());
                    }
                }
                case GameState.WHO_ARE_WE -> {
                    if (!winningSubmissions.isEmpty()) {
                        TextSubmission winningSubmission = winningSubmissions.getFirst();
                        display.setPlayerDescription(winningSubmission.getCurrentText());
                        display.setWhoAreWeSubmission(winningSubmission);
                    }
                }
                case GameState.WHAT_IS_COMING -> {
                    if (!winningSubmissions.isEmpty()) {
                        TextSubmission winningSubmission = winningSubmissions.getFirst();
                        display.setGoalDescription(winningSubmission.getCurrentText());
                        display.setWhatIsOurGoalSubmission(winningSubmission);
                    }
                }
                case GameState.WHAT_ARE_WE_CAPABLE_OF -> createPlayerStatsForCapablePhase(gameCode, winningSubmissions);
                case GameState.WHAT_WILL_BECOME_OF_US -> {
                    // Set successText, neutralText, and failureText based on outcomeType
                    for (TextSubmission winningSubmission : winningSubmissions) {
                        String outcomeType = winningSubmission.getOutcomeType();
                        if (outcomeType != null && !outcomeType.trim().isEmpty()) {
                            switch (outcomeType) {
                                case "success" -> display.setSuccessText(winningSubmission.getCurrentText());
                                case "neutral" -> display.setNeutralText(winningSubmission.getCurrentText());
                                case "failure" -> display.setFailureText(winningSubmission.getCurrentText());
                            }
                        }
                    }
                }
                case GameState.SET_ENCOUNTERS -> addAllSubmissionsToAdventureMap(gameCode, winningSubmissions);
                case GameState.LOCATION_VOTING -> handleLocationVoting(gameSession);
                case GameState.DEFINING_TRAITS_VOTING -> handleDefiningTraitsInternal(gameSession, winningSubmissions);
                case GameState.WHAT_HAPPENS_HERE -> handleWhatHappensHereStreamlined(gameSession, winningSubmissions);
                case GameState.HOW_DOES_THIS_RESOLVE, GameState.HOW_DOES_THIS_RESOLVE_AGAIN -> handleHowDoesThisResolve(gameSession, winningSubmissions);
                case GameState.LOCATION_OPTION_MAKE_CHOICE_VOTING -> handleLocationOptionMakeChoiceVoting(gameSession, winningSubmissions);
                case GameState.MAKE_PARTNER_CHOICE_VOTING -> {} // winner recorded by vote; no state mutation needed here
                case GameState.ACCEPT_PARTNER_CHOICE_VOTING -> handleAcceptPartnerChoiceVoting(gameSession, winningSubmissions);
                case GameState.MAKE_CHOICE_VOTING -> handleMakeChoice(gameSession, winningSubmissions);
                case GameState.MAKE_OUTCOME_CHOICE_VOTING -> handleMakeOutcomeChoices(gameSession, winningSubmissions);
                case GameState.NAVIGATE_VOTING -> handleNavigation(gameCode, winningSubmissions);
                case GameState.WRITE_EPILOGUES -> handleEpilogues(gameSession, winningSubmissions);
            }

            // Update the GameSessionDisplay in the database
            adventureMapDAO.updateGameSessionDisplay(gameCode, display);
        } catch (Exception e) {
            System.err.println("Failed to update GameSessionDisplay with winning submissions: " + e.getMessage());
            throw new GameStateException("Failed to update winning game content with winning submissions", e);
        }
    }

    private void handleEpilogues(GameSession gameSession, List<TextSubmission> winningSubmissions) {
        String gameCode = gameSession.getGameCode();
        List<String> existingEndingBodies = gameSession.getEndings() == null ? new ArrayList<>()
                : gameSession.getEndings().stream().map(Ending::getEndingBody).toList();

        GameBoard gameBoard = gameSession.getGameBoard();
        if (gameBoard == null) {
            gameBoard = new GameBoard();
            gameSession.setGameBoard(gameBoard);
        }

        PlayerCoordinates playerCoords = gameBoard.getPlayerCoordinates();
        if (playerCoords == null) {
            playerCoords = new PlayerCoordinates(0, 0);
            gameBoard.setPlayerCoordinates(playerCoords);
        }

        int currentX = playerCoords.getxCoordinate();
        int y = playerCoords.getyCoordinate();
        boolean encounterAdded = false;

        for (int i = 0; i < winningSubmissions.size(); i++) {
            TextSubmission sub = winningSubmissions.get(i);
            OutcomeType outcomeTypeWithLabel = sub.getOutcomeTypeWithLabel();
            List<Story> associatedStories = new ArrayList<>();
            if (outcomeTypeWithLabel != null
                    && outcomeTypeWithLabel.getSubTypes() != null
                    && !outcomeTypeWithLabel.getSubTypes().isEmpty()) {
                OutcomeType firstSubType = outcomeTypeWithLabel.getSubTypes().getFirst();
                if (firstSubType != null && firstSubType.getSubTypes() != null && !firstSubType.getSubTypes().isEmpty()) {
                    OutcomeType storySubType = firstSubType.getSubTypes().getFirst();
                    associatedStories = storyDAO.getAuthorStoriesByStoryId(gameCode, storySubType.getId());
                }
            }

            if (!existingEndingBodies.contains(sub.getCurrentText())) {
                Ending ending = new Ending();
                String playerId = outcomeTypeWithLabel != null ? outcomeTypeWithLabel.getId() : null;
                ending.setPlayerId(playerId);
                ending.setPlayerUsername(outcomeTypeWithLabel != null ? outcomeTypeWithLabel.getLabel() : null);
                ending.setAuthorId(sub.getAuthorId());
                ending.setEndingBody(sub.getCurrentText());
                ending.setAssociatedStories(associatedStories);
                ending.setDidWeSucceed("DESTINY_ACHIEVED".equals(sub.getOutcomeType()));

                endingDAO.createEnding(gameCode, ending);

                // storyId is overloaded to hold the associated playerId for EPILOGUE encounters
                EncounterLabel encounterLabel = new EncounterLabel(
                        outcomeTypeWithLabel != null ? outcomeTypeWithLabel.getLabel() : "");
                Encounter encounter = new Encounter(encounterLabel, EncounterType.EPILOGUE, playerId, ending.getEndingBody());
                gameBoard.setEncounter(currentX + i, y, encounter);
                encounterAdded = true;
            }
        }

        if (encounterAdded) {
            gameSessionDAO.updateDungeonGrid(gameCode, gameBoard);
        }
    }

    private void handleMakeOutcomeChoices(GameSession gameSession, List<TextSubmission> winningSubmissions) {
        Story story = gameSession.getStoryAtCurrentPlayerCoordinates();
        TextSubmission winningSubmission = winningSubmissions.getFirst();

        // Update story successText (existing behavior)
        if (story != null && !winningSubmissions.isEmpty()) {
            String successText = winningSubmission.getCurrentText();
            if (successText != null && !successText.isEmpty()) {
                Option selectedOption = story.getSelectedOption();
                if (selectedOption != null) {
                    selectedOption.setSuccessText(successText);
                    selectedOption.setSelectedForkId(winningSubmission.getSubmissionId());
                }
            }
        }

        List<Repercussion> repercussions = new ArrayList<>(winningSubmission.getAdditions().stream().filter(addition ->
                        addition.getRepercussion() != null && !addition.getRepercussion().getRepercussionType().isEmpty())
                .map(TextAddition::getRepercussion).toList());

        if (story != null) {
            if (story.getRepercussions() != null && !story.getRepercussions().isEmpty()) {
                repercussions.addAll(story.getRepercussions().stream().filter(Objects::nonNull).toList());
            }

            OutcomeFork outcomeFork = story.getSelectedOption().getSelectedOutcomeFork();
            if (outcomeFork != null) {
                story.getSelectedOption().getSelectedOutcomeFork().setRepercussions(repercussions);
                if (!repercussions.isEmpty() || getTeamedUpPlayer(gameSession, story).isPresent()) {
                    handleRepercussions(gameSession, story, repercussions);
                }
                storyDAO.updateStory(story);
            }
        }
    }

    private Optional<Player> getTeamedUpPlayer(GameSession gameSession, Story story) {
        return gameSession.getPlayers().stream()
                .filter(p -> p.getAuthorId().equals(story.getSelectedOptionId()))
                .findFirst();
    }

    private void handleRepercussions(GameSession gameSession, Story story, List<Repercussion> repercussions) {
        List<String> outcomeDisplay = new ArrayList<>();
        Set<String> updatedPlayerIds = new HashSet<>(
                handlePartnerRelationship(gameSession, story, outcomeDisplay)
        );

        // Resolve which players are at this story vs all players. Copied so the story's own
        // playerIds/partnerIds aren't mutated and persisted by storyDAO.updateStory.
        List<String> storyPlayerIds = new ArrayList<>(story.getPlayerIds());
        storyPlayerIds.addAll(story.getPartnerIds());
        getTeamedUpPlayer(gameSession, story).ifPresent(p -> storyPlayerIds.add(p.getAuthorId()));

        List<Player> allPlayers = gameSession.getPlayers();
        List<Player> storyPlayers = allPlayers.stream()
                .filter(p -> storyPlayerIds.contains(p.getAuthorId()))
                .toList();

        AdventureMap adventureMap = gameSession.getAdventureMap();

        List<Trait> newTraits = new ArrayList<>(repercussions.stream()
                .filter(a -> (
                        RepercussionType.TRAIT.getName().equals(a.getRepercussionType())
                        || RepercussionType.TITLE.getName().equals(a.getRepercussionType())
                        || RepercussionType.DESTINY.getName().equals(a.getRepercussionType())
                ))
                .map(Trait::new)
                .toList());

        if (!repercussions.isEmpty()
            && repercussions.stream().anyMatch(
                    a -> RepercussionType.COMPANION.getName().equals(a.getRepercussionType()))) {
            newTraits.add(new Trait(story.getEncounterLabel().getEncounterLabel(), TraitType.COMPANION));
        }

        if (!newTraits.isEmpty()) {
            updatedPlayerIds.addAll(
                    handleNewTraitRepercussions(newTraits, storyPlayers, outcomeDisplay, adventureMap, gameSession.getGameCode())
            );
        }

        boolean hasSpread = repercussions.stream()
                .anyMatch(a -> RepercussionType.ALL_PLAYERS.getName().equals(a.getRepercussionType()));

        if (hasSpread) {
            updatedPlayerIds.addAll(
                    handleSpread(newTraits, story, outcomeDisplay, allPlayers, storyPlayerIds, gameSession.getRoundNumber())
            );
        }

        if (repercussions.isEmpty() && gameSession.getRoundNumber() < 2) {
            String encounterLabel = (story.getEncounterLabel() != null
                    && story.getEncounterLabel().getEncounterLabel() != null)
                    ? story.getEncounterLabel().getEncounterLabel()
                    : "This encounter";
            outcomeDisplay.add(encounterLabel + "\" may return again next round.");
        }

        // Persist affected players, in one write
        gameSessionDAO.updatePlayers(gameSession.getGameCode(), allPlayers.stream()
                .filter(player -> updatedPlayerIds.contains(player.getAuthorId()))
                .toList());

        // Persist outcomeDisplay on the active player session
        if (!outcomeDisplay.isEmpty()) {
            ActivePlayerSession activePlayerSession = gameSession.getActivePlayerSession();
            activePlayerSession.setGameCode(gameSession.getGameCode());
            activePlayerSession.setOutcomeDisplay(outcomeDisplay);
            activeSessionDAO.updateActivePlayerSession(gameSession.getGameCode(), activePlayerSession);
        }
    }

    private @NonNull Set<String> handlePartnerRelationship(GameSession gameSession, Story story, List<String> outcomeDisplay) {
        Optional<Player> player = gameSession.getPlayers().stream()
                .filter(p -> p.getAuthorId().equals(story.getPlayerId()))
                .findFirst();
        if (player.isEmpty()) {
            return Set.of();
        }

        Optional<Player> partneredPlayer = getTeamedUpPlayer(gameSession, story);
        if (partneredPlayer.isEmpty()) {
            return Set.of();
        }

        return handleNewRelationshipTraits(partneredPlayer.get(), player.get(), outcomeDisplay);
    }

    private @NonNull Set<String> handleNewRelationshipTraits(Player teamedUpPlayer, Player storyPlayer, List<String> outcomeDisplay) {
        // Sorted so the pair shares one id regardless of whose story it is
        String partnerId = Stream.of(teamedUpPlayer.getAuthorId(), storyPlayer.getAuthorId())
                .sorted()
                .collect(Collectors.joining());

        String relationshipLabel = "partner ";
        if (storyPlayer.getTraits() != null
                && storyPlayer.getTraits().stream().anyMatch(t -> partnerId.equals(t.getTraitId()))) {
            relationshipLabel = "besties ";
        }

        Set<String> updatedPlayerIds = new HashSet<>();
        updatedPlayerIds.addAll(
                applyTraitToPlayers(new Trait(partnerId, relationshipLabel + "(" + storyPlayer.getUserName() + ")",  TraitType.RELATIONSHIP), List.of(teamedUpPlayer))
        );
        updatedPlayerIds.addAll(
                applyTraitToPlayers(new Trait(partnerId, relationshipLabel + "(" + teamedUpPlayer.getUserName() + ")",  TraitType.RELATIONSHIP), List.of(storyPlayer))
        );
        outcomeDisplay.add("Your relationship with " + teamedUpPlayer.getDisplayName() + " levelled up!");
        return updatedPlayerIds;
    }

    private Set<String> handleSpread(List<Trait> newTraits, Story story, List<String> outcomeDisplay, List<Player> allPlayers, List<String> storyPlayerIds, int roundNumber) {
        Set<String> updatedPlayerIds = new HashSet<>();
        if (newTraits.isEmpty()) {
            String encounterLabel = (story.getEncounterLabel() != null
                    && story.getEncounterLabel().getEncounterLabel() != null)
                    ? story.getEncounterLabel().getEncounterLabel()
                    : "this encounter";

            if (roundNumber > 1) {
                outcomeDisplay.add("All of us feel the impact of this");
            } else {
                outcomeDisplay.add("If we encounter \"" + encounterLabel + "\" again, all players at that location must rise to the challenge together.");
            }
            if (story.getRepercussions() == null) {
                story.setRepercussions(new ArrayList<>());
            }
            List<Repercussion> repercussions = story.getSelectedOption().getSelectedOutcomeFork().getRepercussions();
            story.getRepercussions().addAll(repercussions);
        } else {
            List<Player> nonStoryPlayers = allPlayers.stream()
                    .filter(p -> !storyPlayerIds.contains(p.getAuthorId()))
                    .toList();
            List<Player> impactedPlayers = getPlayersAtStoryLocation(nonStoryPlayers, story);
            for (Trait trait : newTraits) {
                updatedPlayerIds.addAll(applyTraitToPlayers(trait, impactedPlayers));
                String locationLabel = "";
                if (story.getLocation() != null && story.getLocation().getId() != null && !story.getLocation().getId().isEmpty()) {
                    locationLabel = " at " + story.getLocation().getLabel();
                }

                String typeWord = getTypeWord(trait);
                outcomeDisplay.add("All players" + locationLabel + " gained the " + typeWord + " \"" + trait.getTraitLabel() + "\"!");
            }
        }
        return updatedPlayerIds;
    }

    private @NonNull Set<String> handleNewTraitRepercussions(List<Trait> newTraits, List<Player> storyPlayers, List<String> outcomeDisplay, AdventureMap adventureMap, String gameCode) {
        // TRAIT + TITLE repercussions → story players only
        Set<String> updatedPlayerIds = new HashSet<>();
        for (Trait trait : newTraits) {
            updatedPlayerIds.addAll(applyTraitToPlayers(trait, storyPlayers));
            String typeWord = getTypeWord(trait);
            String both = storyPlayers.size() == 2 ? "both " : "";
            outcomeDisplay.add("You " + both + "gained the " + typeWord + " \"" + trait.getTraitLabel() + "\"!");
        }

        // Persist new traits to AdventureMap
        if (!newTraits.isEmpty()) {
            adventureMap.updateTraits(newTraits);
            adventureMapDAO.updateGameSessionAdventureMap(gameCode, adventureMap);
        }
        return updatedPlayerIds;
    }

    private static @NonNull String getTypeWord(Trait trait) {
        if (trait.getTraitType() == TraitType.TITLE) {
            return "title";
        }
        if (trait.getTraitType() == TraitType.COMPANION) {
            return "companion";
        }
        if (trait.getTraitType() == TraitType.DESTINY) {
            return "destiny";
        }
        return "trait";
    }

    private Set<String> applyTraitToPlayers(Trait trait, List<Player> players) {
        Set<String> updatedPlayerIds = new HashSet<>();
        for (Player player : players) {
            if (player.getTraits() == null) player.setTraits(new ArrayList<>());
            if (player.getTraits().stream().noneMatch(t -> t.getTraitLabel().equals(trait.getTraitLabel()))) {
                player.getTraits().add(trait);
                updatedPlayerIds.add(player.getAuthorId());
            }
        }
        return updatedPlayerIds;
    }

    /**
     * Adds all submissions to AdventureMap as EncounterLabels (streamlined mode for SET_ENCOUNTERS)
     */
    private void addAllSubmissionsToAdventureMap(String gameCode, List<TextSubmission> winningSubmissions) {
        try {
            if (winningSubmissions.isEmpty()) {
                return;
            }

            GameSession gameSession = gameReadHelper.getGameWithMap(gameCode);
            AdventureMap adventureMap = gameSession.getAdventureMap();
            if (adventureMap == null) {
                adventureMap = new AdventureMap();
                gameSession.setAdventureMap(adventureMap);
            }

            if (adventureMap.getEncounterLabels() == null) {
                adventureMap.setEncounterLabels(new ArrayList<>());
            }

            // Create EncounterLabels for all submissions
            boolean locationVoting = featureFlagHelper.getFlagValue("locationVoting");
            List<EncounterLabel> encounterLabels = new ArrayList<>();
            for (TextSubmission submission : winningSubmissions) {
                EncounterLabel label = new EncounterLabel(
                    submission.getCurrentText(),
                    submission
                );
                if (locationVoting
                        && submission.getOutcomeTypeWithLabel() != null
                        && submission.getOutcomeTypeWithLabel().getId() != null
                        && !submission.getOutcomeTypeWithLabel().getId().isEmpty()) {
                    label.setLocationId(submission.getOutcomeTypeWithLabel().getId());
                }
                encounterLabels.add(label);
            }
            adventureMap.getEncounterLabels().addAll(encounterLabels);

            // Update AdventureMap in Firestore
            gameSession.setAdventureMap(adventureMap);
            gameSession.setGameBoard(new GameBoard());
            adventureMapDAO.updateGameSessionAdventureMap(gameSession.getGameCode(), adventureMap);
        } catch (Exception e) {
            System.err.println("Failed to add submissions to AdventureMap: " + e.getMessage());
            e.printStackTrace();
        }
    }

    /**
     * Pre-populates the LOCATION_VOTING phase with one TextSubmission per top-3 location by encounter count.
     * Should be called when entering LOCATION_VOTING game state.
     */
    public void initializeLocationVoting(String gameCode) {
        try {
            GameSession gameSession = gameReadHelper.getGameWithMap(gameCode);
            AdventureMap adventureMap = gameSession.getAdventureMap();
            if (adventureMap == null || adventureMap.getLocations() == null || adventureMap.getLocations().isEmpty()) {
                return;
            }

            // Each round has its own LOCATION_VOTING phase (PhasePaths). Round 1 picks a pool covering
            // rounds 1 and 2 and votes on its first half; round 2 copies the second half into its own phase.
            List<TextSubmission> existingSubmissions = getPhaseSubmissions(gameSession, LOCATION_VOTING);
            List<Location> selectedLocations = new ArrayList<>();
            boolean isRoundZero = gameSession.getRoundNumber() == 0;

            if (existingSubmissions.isEmpty() && gameSession.getRoundNumber() >= 2) {
                existingSubmissions = copySecondHalfOfRoundOneLocations(gameSession);
            }

            if (existingSubmissions.isEmpty()) {
                List<Player> players = gameSession.getPlayers();
                int playerCount = players != null ? players.size() : 0;
                if (playerCount == 0) return;
                List<Location> filteredLocations = adventureMap.getLocations().stream()
                        .filter(l -> isRoundZero == l.isStartingLocation())
                        .toList();
                List<Location> candidateLocations = new ArrayList<>(filteredLocations);
                Collections.shuffle(candidateLocations);
                selectedLocations = candidateLocations.subList(0, Math.min(playerCount, candidateLocations.size()));

                List<TextSubmission> locationSubmissions = new ArrayList<>();
                for (Location location : selectedLocations) {
                    TextSubmission submission = new TextSubmission();
                    submission.setSubmissionId(location.getId());
                    submission.setCurrentText(location.getLabel());
                    submission.setOriginalText(location.getDescription());
                    submission.setOutcomeType(location.getIconDirectory());
                    submission.setCreatedAt(Timestamp.now());
                    submission.setLastModified(Timestamp.now());
                    locationSubmissions.add(submission);
                }
                putPhaseSubmissions(gameSession, LOCATION_VOTING, locationSubmissions);
            } else {
                Set<String> existingIds = existingSubmissions.stream()
                        .map(TextSubmission::getSubmissionId)
                        .collect(Collectors.toSet());
                selectedLocations = adventureMap.getLocations().stream()
                        .filter(l -> existingIds.contains(l.getId()))
                        .collect(Collectors.toList());
            }

            initializeLocationOptionMakeChoiceVoting(gameSession, selectedLocations);
        } catch (Exception e) {
            System.err.println("Failed to initialize LOCATION_VOTING phase: " + e.getMessage());
            e.printStackTrace();
        }
    }

    /**
     * Writes the second half of round 1's location pool (by insertOrder) into this round's
     * LOCATION_VOTING phase. Empty if round 1 had no pool, so the caller picks a fresh one.
     */
    private List<TextSubmission> copySecondHalfOfRoundOneLocations(GameSession gameSession) {
        List<TextSubmission> roundOnePool = collaborativeTextDAO.getSubmissions(
                PhasePaths.phasePath(gameSession, LOCATION_VOTING, 1));
        List<TextSubmission> secondHalf = new ArrayList<>(
                roundOnePool.subList((roundOnePool.size() + 1) / 2, roundOnePool.size()));
        putPhaseSubmissions(gameSession, LOCATION_VOTING, secondHalf);
        return secondHalf;
    }

    private void initializeLocationOptionMakeChoiceVoting(GameSession gameSession, List<Location> selectedLocations) {
        // Option IDs are the document IDs, so re-writing an option that already exists just overwrites it.
        List<TextSubmission> optionSubmissions = new ArrayList<>();
        for (Location location : selectedLocations) {
            if (location.getOptions() == null) continue;
            for (Option option : location.getOptions()) {
                TextSubmission submission = new TextSubmission();
                submission.setSubmissionId(option.getOptionId());
                submission.setCurrentText(option.getOptionText());
                submission.setOutcomeType(location.getId());
                submission.setCreatedAt(Timestamp.now());
                submission.setLastModified(Timestamp.now());
                optionSubmissions.add(submission);
            }
        }
        putPhaseSubmissions(gameSession, LOCATION_OPTION_MAKE_CHOICE_VOTING, optionSubmissions);
    }

    /**
     * Sets each player's selectedLocationId from their individual vote in the LOCATION_VOTING phase.
     * The vote's submissionId = the locationId the player chose.
     */
    private void handleLocationVoting(GameSession gameSession) {
        try {
            String gameCode = gameSession.getGameCode();
            Map<String, List<PlayerVote>> playerVotes = getPhaseVotes(gameSession, LOCATION_VOTING);
            Set<String> updatedPlayerIds = new HashSet<>();

            for (Map.Entry<String, List<PlayerVote>> entry : playerVotes.entrySet()) {
                String playerId = entry.getKey();
                List<PlayerVote> votes = entry.getValue();
                if (votes == null || votes.isEmpty()) continue;

                String locationId = votes.getFirst().getSubmissionId();
                if (locationId == null || locationId.isEmpty()) continue;

                gameSession.getPlayers().stream()
                        .filter(p -> p.getAuthorId().equals(playerId))
                        .findFirst()
                        .ifPresent(player -> {
                            player.setSelectedLocationId(locationId);
                            updatedPlayerIds.add(playerId);
                        });
            }

            updatedPlayerIds.addAll(handleLocationTraits(gameSession));
            // Every voter's location and any location traits, in one write
            gameSessionDAO.updatePlayers(gameCode, gameSession.getPlayers().stream()
                    .filter(player -> updatedPlayerIds.contains(player.getAuthorId()))
                    .toList());
        } catch (Exception e) {
            System.err.println("Failed to handle LOCATION_VOTING: " + e.getMessage());
            e.printStackTrace();
        }
    }

    /** Grants each player their selected location's traits; returns who changed (the caller persists them). */
    private Set<String> handleLocationTraits(GameSession gameSession) {
        String gameCode = gameSession.getGameCode();
        Set<String> updatedPlayerIds = new HashSet<>();
        List<Location> locations= gameSession.getAdventureMap() != null
                ? gameSession.getAdventureMap().getLocations()
                : adventureMapDAO.getLocations(gameCode);

        for (Player player : gameSession.getPlayers()) {
            String selectedLocationId = player.getSelectedLocationId();
            if (selectedLocationId == null || selectedLocationId.isEmpty()) continue;

            Location playerLocation = locations.stream()
                    .filter(loc -> selectedLocationId.equals(loc.getId()))
                    .findFirst().orElse(null);

            if (playerLocation == null || playerLocation.getTraits() == null || playerLocation.getTraits().isEmpty()) continue;

            Set<String> existingTraitIds = player.getTraits() == null ? new HashSet<>() :
                    player.getTraits().stream().map(Trait::getTraitId).collect(Collectors.toSet());

            List<Trait> newTraits = playerLocation.getTraits().stream()
                    .filter(trait -> trait.getTraitId() != null && !existingTraitIds.contains(trait.getTraitId()))
                    .toList();

            if (newTraits.isEmpty()) continue;

            for (Trait trait : newTraits) {
                applyTraitToPlayers(trait, List.of(player));
            }
            updatedPlayerIds.add(player.getAuthorId());
        }
        return updatedPlayerIds;
    }

    void setLocationTraitOutcomeDisplay(List<Player> players, Location playerLocation, ActivePlayerSession activePlayerSession) {
        if (playerLocation == null) return;

        List<Player> playersAtCurrentLocation = players.stream()
                .filter(p -> playerLocation.getId().equals(p.getSelectedLocationId()))
                .toList();

        List<String> outcomeMessages = new ArrayList<>();

        for (Player player : playersAtCurrentLocation) {
            String selectedLocationId = player.getSelectedLocationId();
            if (selectedLocationId == null || selectedLocationId.isEmpty()) continue;

            if (playerLocation.getTraits() == null || playerLocation.getTraits().isEmpty()) continue;

            for (Trait trait : playerLocation.getTraits()) {
                if (trait.getTraitId() != null) {
                    outcomeMessages.add(player.getUserName() + " gained the " + getTypeWord(trait) + " '" + trait.getTraitLabel() + "'");
                }
            }
        }

        if (!outcomeMessages.isEmpty()) {
            activePlayerSession.setOutcomeDisplay(outcomeMessages);
            activeSessionDAO.updateActivePlayerSession(activePlayerSession.getGameCode(), activePlayerSession);
        }
    }

    /**
     * Handles WHAT_HAPPENS_HERE phase in streamlined mode: Creates stories for each winning submission
     * using encounterLabels from AdventureMap and places them on the game board
     */
    private void handleWhatHappensHereStreamlined(GameSession gameSession, List<TextSubmission> winningSubmissions) {
        try {
            if (winningSubmissions.isEmpty()) {
                return;
            }

            String gameCode = gameSession.getGameCode();
            GameBoard gameBoard = gameSession.getGameBoard();
            if (gameBoard == null) {
                gameBoard = new GameBoard();
                gameSession.setGameBoard(gameBoard);
            }

            PlayerCoordinates playerCoords = gameBoard.getPlayerCoordinates();
            if (playerCoords == null) {
                playerCoords = new PlayerCoordinates(0, 0);
                gameBoard.setPlayerCoordinates(playerCoords);
            }

            AdventureMap adventureMap = gameSession.getAdventureMap();
            if (adventureMap == null || adventureMap.getEncounterLabels() == null) {
                System.err.println("AdventureMap or encounterLabels not found");
                return;
            }

            int currentX = playerCoords.getxCoordinate();
            int y = playerCoords.getyCoordinate();

            // When locationVoting is on, group same-location encounters adjacent to each other
            boolean locationVoting = featureFlagHelper.getFlagValue("locationVoting");
            if (locationVoting && adventureMap.getEncounterLabels() != null) {
                // outcomeTypeWithLabel.getId() is the locationId when locationVoting is on
                winningSubmissions = winningSubmissions.stream()
                        .sorted(Comparator.comparing(sub ->
                            sub.getOutcomeTypeWithLabel() != null ? sub.getOutcomeTypeWithLabel().getId() : ""))
                        .collect(Collectors.toList());
            }

            Map<String, PlayerSortResult> playersAssignedForDistribution = new HashMap<>();
            int offsetValue = MAKE_CHOICE_VOTING.getPhaseId().getOutcomeTypeOffset(gameSession.getPlayers().size());
            for (Player player: gameSession.getPlayers()) {
                PlayerSortResult playerSortResult = OutcomeTypeHelper.getPlayerAssignment(gameSession, player.getAuthorId(), offsetValue);
                playersAssignedForDistribution.put(playerSortResult.getAssignedAuthor().getAuthorId(), playerSortResult);
            }

            // Every new story (submitted and pre-canned), written together before the board
            List<Story> newStories = new ArrayList<>();

            for (int i = 0; i < winningSubmissions.size(); i++) {
                TextSubmission submission = winningSubmissions.get(i);

                OutcomeType encounterOutcomeType = submission.getOutcomeTypeWithLabel();
                if (encounterOutcomeType == null) {
                    System.err.println("EncounterLabel not found for submission id: " + submission.getSubmissionId());
                    continue;
                }

                // When locationVoting is on, outcomeTypeWithLabel is the location parent;
                // unwrap the actual encounter from the first subType
                OutcomeType actualEncounterType = encounterOutcomeType;
                Location storyLocation = null;
                if (locationVoting && encounterOutcomeType.getSubTypes() != null && !encounterOutcomeType.getSubTypes().isEmpty()) {
                    actualEncounterType = encounterOutcomeType.getSubTypes().getFirst();
                    String locationId = encounterOutcomeType.getId();
                    if (adventureMap.getLocations() != null) {
                        storyLocation = adventureMap.getLocations().stream()
                                .filter(l -> l.getId().equals(locationId))
                                .findFirst().orElse(null);
                    }
                }

                EncounterLabel encounterLabel = new EncounterLabel(actualEncounterType.getId(), actualEncounterType.getLabel());

                // Create a new story with the encounterLabel and submission text
                Story story = new Story();
                story.setNewStoryId();
                story.setRoundNumber(gameSession.getRoundNumber());
                story.setPrompt(submission.getCurrentText());
                story.setGameCode(gameCode);
                story.setEncounterLabel(encounterLabel);
                story.setCreatedAt(Timestamp.now());
                if (storyLocation != null) {
                    story.setLocation(storyLocation);
                }

                if (submission.getAdditions() != null && !submission.getAdditions().isEmpty()) {
                    List<Repercussion> submittedRepercussions = submission
                            .getAdditions().stream()
                            .filter(Objects::nonNull)
                            .map(TextAddition::getRepercussion)
                            .filter(Objects::nonNull)
                            .toList();
                    if (!submittedRepercussions.isEmpty()) {
                        story.setRepercussions(submittedRepercussions);
                    }
                }
                String clarifier = submission.getOutcomeTypeWithLabel().getClarifier();
                if (clarifier != null && !clarifier.isEmpty()) {
                    story.setPrequelStoryId(clarifier);
                    Story prequelStory = gameSession.getStories().stream().filter(existingStory -> existingStory.getStoryId().equals(clarifier)).findFirst().orElse(null);
                    if (prequelStory != null) {
                        OutcomeFork outcomeFork = prequelStory.getSelectedOption().getSelectedOutcomeFork();

                        if (outcomeFork != null && outcomeFork.getRepercussions() != null) {
                            List<String> repercussionTypes = outcomeFork.getRepercussions()
                                    .stream().map(Repercussion::getRepercussionType).toList();
                            if (!repercussionTypes.isEmpty()
                                    && repercussionTypes.stream().allMatch(t -> RepercussionType.ALL_PLAYERS.getName().equals(t))) {
                                List<Player> impactedPlayers = getPlayersAtStoryLocation(gameSession.getPlayers(), story);
                                story.setPlayerIds(impactedPlayers.stream().map(Player::getAuthorId).toList());
                            }
                        }
                    }
                }
                
                // Set authorId to the original author from the first addition (for branched submissions)
                // or use the submission's authorId (for new submissions)
                String originalAuthorId = submission.getOriginalAuthorId();
                story.setAuthorId(originalAuthorId);
                String playerId = playersAssignedForDistribution.get(originalAuthorId).getPlayer().getAuthorId();
                story.setPlayerId(playerId);
                if (story.getPlayerIds() == null) {
                    story.setPlayerIds(new ArrayList<>());
                }
                if (!story.getPlayerIds().contains(playerId)) {
                    story.getPlayerIds().add(playerId);
                }

                newStories.add(story);

                // Create encounter with the story
                Encounter encounter = new Encounter(
                    encounterLabel,
                    EncounterType.NORMAL,
                    story.getStoryId(),
                    story.getPrompt()
                );

                // Place first submission at player coordinates, subsequent ones at x+1, x+2, etc.
                int x = currentX + i;
                gameBoard.setEncounter(x, y, encounter);
            }

            // Create pre-canned stories for players who didn't contribute a winning submission
            List<Story> preCannedStories = getPreCannedStories(gameSession, winningSubmissions);
            for (int i = 0; i < preCannedStories.size(); i++) {
                Story preCannedStory = preCannedStories.get(i);
                String playerId = playersAssignedForDistribution.get(preCannedStory.getAuthorId()).getPlayer().getAuthorId();
                preCannedStory.setPlayerId(playerId);
                preCannedStory.getPlayerIds().add(playerId);
                preCannedStory.setRoundNumber(gameSession.getRoundNumber());

                newStories.add(preCannedStory);

                Encounter encounter = new Encounter(
                    preCannedStory.getEncounterLabel(),
                    EncounterType.NORMAL,
                    preCannedStory.getStoryId(),
                    preCannedStory.getPrompt()
                );

                int x = currentX + winningSubmissions.size() + i;
                gameBoard.setEncounter(x, y, encounter);
            }

            storyDAO.createStories(gameCode, newStories, gameSession.getRoundNumber());

            // Update the game board in Firestore
            gameSessionDAO.updateDungeonGrid(gameCode, gameBoard);
        } catch (Exception e) {
            System.err.println("Failed to handle WHAT_HAPPENS_HERE (streamlined): " + e.getMessage());
            e.printStackTrace();
        }
    }

    private List<Player> getPlayersAtStoryLocation(List<Player> allPlayers, Story story) {
        if (story.getLocation() == null || story.getLocation().getId() == null || story.getLocation().getId().isEmpty()) {
            return allPlayers;
        }

        return allPlayers
                .stream()
                .filter(player -> player.getSelectedLocationId().equals(story.getLocation().getId()))
                .toList();
    }

    private List<Story> getPreCannedStories(GameSession gameSession, List<TextSubmission> winningSubmissions) {
        Set<String> winningAuthorIds = winningSubmissions.stream()
                .map(TextSubmission::getOriginalAuthorId)
                .collect(Collectors.toSet());

        List<Story> preCannedStories = new ArrayList<>();
        for (Player player : gameSession.getPlayers()) {
            if (winningAuthorIds.contains(player.getAuthorId())) {
                continue;
            }

            Story story = new Story();
            story.setNewStoryId();

            List<List<String>> preCannedPrompts = getPreCannedEncounters();

            Collections.shuffle(preCannedPrompts);
            List<String> selectedStory = preCannedPrompts.subList(0, 1).getFirst();
            String selectedEncounter = selectedStory.get(0);
            story.setEncounterLabel(new EncounterLabel(selectedEncounter));
            String selectedPrompt = selectedStory.get(1);
            story.setPrompt(selectedPrompt);

            story.setAuthorId(player.getAuthorId());
            story.setGameCode(gameSession.getGameCode());
            story.setCreatedAt(Timestamp.now());
            preCannedStories.add(story);
        }
        return preCannedStories;
    }

    public static @NonNull List<List<String>> getPreCannedEncounters() {
        return new ArrayList<>(List.of(
                List.of("The Slime Lord", "The local slime lord can't find his favorite barrel to occupy..."),
                List.of("Rather Handsome Cherry Dabniel", "Rather Handsome Cherry Dabniel has fallen into a bottomless ale tankard.  He's too handsome to survive amongst the magic fiends that dwell in that enchanted place, you must save Rather Handsome Cherry Dabniel!"),
                List.of("Fight Bugs", "You chance upon bugs, locked in deadly battle."),
                List.of("Regular Sized Cats", "You waltz into ye ole tavern. There are two ye ole cats waiting to take your order. They are not fat, rather regular sized."),
                List.of("The Magic Maze", "The ground opens up beneath you and you find yourself flung into a magic underground labyrinth."),
                List.of("A Swarm of Lightening Bugs", "It’s dusk and the creatures are all singing their nightly serenades - you know … hoo hoo and chirp… you notice a little deeper in and under the canopy - a thousand lightening bugs swarming around something big… you hike in to see what it’s all about…"),
                List.of("A Festival!", "A Festival is in full motion, kites sail, children laugh, and fried goods can be acquired on every street corner."),
                List.of("A Shady Tavern", "A hooded figure sits in the shadowed corner of the tavern, there is an air of skullduggery and magic about them. They give you a knowing look and beckon you over. You leave your stool at the bar and join them away from the hustle and bustle."),
                List.of("Strange Ritual Grounds", "Masked cultists block your way saying you are trespassing on their sacred site, and you must pay tribute for their god's blessing or die for the disrespect."),
                List.of("An Ex-Lover", "You stop for a hard earned ale when your old flame, Sam Longbutt, sidles up to you. \"Been a while.\" they say and wink."),
                List.of("A Pastoral Altar", "You see an old man here vandalizing the altar to the God of Harvest, Erysus! As he turns to you his eyes appear dark and black! What do you do!?")
        ));
    }

    public static @NonNull List<String> getPreCannedEncounterLabels() {
        return new ArrayList<>(
                List.of(
                        "Altar to Erysus, Goddess of Harvest!",
                        "Altar to Dorsyn, Goddess of Craftwork",
                        "A Small Unintelligible Bat",
                        "Joust Ball, a Sport You've Never Heard of",
                        "A Talking Horse",
                        "Sam Wan the Kickin Man",
                        "Beef Wellington, your old rival",
                        "Sneaky Raccoons",
                        "The Golden Sauce Ladle",
                        "Someone Claiming to be The Chosen Hero",
                        "A box that is too small but also too big",
                        "Smart People, Ugh",
                        "Your Parents!",
                        "A Crystal of Pure Fear",
                        "A Treasure Chest",
                        "A pile of buttons",
                        "Abnormally large mice",
                        "The Sing Song Man",
                        "Scissor Face",
                        "A Woman spouting poetry",
                        "Ugnub the Wise",
                        "A pool of deep water",
                        "Gnats!",
                        "Zebra frog babies",
                        "The Tall Far Bear",
                        "A nest of eggs",
                        "Snowmen",
                        "Snowomen",
                        "A Gnarled Mercenary",
                        "Goesa, Queen of the Fae"
                )
        );
    }

    /**
     * Handles HOW_DOES_THIS_RESOLVE phase: Updates Option.successText for each winning submission
     * If a submission has outcomeTypeWithLabel with subTypes, adds a new option to the matching story
     * and removes the corresponding submission from WHAT_CAN_WE_TRY phase
     */
    private void handleHowDoesThisResolve(GameSession gameSession, List<TextSubmission> winningSubmissions) {
        try {

            //TODO: Make MAKE_CHOICE_VOTING handle players who end up with no stories as a result. They should wrap around and collab.
            if (winningSubmissions.isEmpty()) {
                return;
            }

            String gameCode = gameSession.getGameCode();
            List<Story> stories = gameSession.getStories();

            if (stories == null || stories.isEmpty()) {
                return;
            }

            // WHAT_CAN_WE_TRY submissions to remove (one per resolved option), deleted in one batch below
            Set<String> resolvedWhatCanWeTryIds = new LinkedHashSet<>();
            // Stories the winners add options/forks to, written once each in one transaction below
            List<Story> updatedStories = new ArrayList<>();

            // Process each winning submission
            for (TextSubmission winner : winningSubmissions) {
                OutcomeType storyOutcomeType = winner.getOutcomeTypeWithLabel();
                
                // Check if this submission has subTypes (new structure)
                if (storyOutcomeType != null
                        && storyOutcomeType.getSubTypes() != null
                        && !storyOutcomeType.getSubTypes().isEmpty()) {
                    
                    // Find the story where storyId matches the outcomeTypeWithLabel.id
                    String storyId = storyOutcomeType.getId();
                    Story matchingStory = stories.stream()
                            .filter(story -> story.getStoryId().equals(storyId))
                            .findFirst()
                            .orElse(null);
                    
                    if (matchingStory != null) {
                        // Process each subType
                        for (OutcomeType optionOutcomeType : storyOutcomeType.getSubTypes()) {
                            String optionId = optionOutcomeType.getId();
                            String optionText = optionOutcomeType.getLabel();
                            
                            if (optionId != null && !optionId.isEmpty()
                                    && optionText != null && !optionText.isEmpty()) {
                                
                                // Initialize options list if null
                                if (matchingStory.getOptions() == null) {
                                    matchingStory.setOptions(new ArrayList<>());
                                }
                                
                                // Check if option with this ID already exists
                                List<Option> matchingOptions = matchingStory.getOptions().stream()
                                        .filter(opt -> opt.getOptionId().equals(optionId)).toList();
                                
                                if (matchingOptions.isEmpty()) {
                                    // Add new option with subType.id as optionId and subType.label as successText
                                    Option newOption = new Option();
                                    newOption.setOptionText(optionText);
                                    newOption.setOptionId(optionId);
                                    newOption.setSuccessText(winner.getCurrentText());
                                    String originalAuthorId = winner.getOriginalAuthorId();
                                    newOption.setOutcomeAuthorId(originalAuthorId);
                                    matchingStory.getOptions().add(newOption);
                                    newOption.setOutcomeForks(List.of(new OutcomeFork(winner)));
                                    
                                    // Update the story
                                    matchingStory.setGameCode(gameCode);
                                } else {
                                    Option option = matchingOptions.getFirst();

                                    if (option.getOutcomeForks() == null) {
                                        List<OutcomeFork> outcomeForks = new ArrayList<>();
                                        outcomeForks.add(new OutcomeFork(winner));
                                        option.setOutcomeForks(outcomeForks);
                                    } else {
                                        List<String> existingForkIds = option.getOutcomeForks().stream().map(
                                                outcomeFork -> outcomeFork.getTextSubmission().getSubmissionId()).toList();
                                        if (!existingForkIds.contains(winner.getSubmissionId())) {
                                            List<OutcomeFork> outcomeForks = new ArrayList<>(option.getOutcomeForks());
                                            outcomeForks.add(new OutcomeFork(winner));
                                            option.setOutcomeForks(outcomeForks);
                                            option.setSuccessText(winner.getOriginalText());
                                        }
                                    }
                                }

                                updatedStories.add(matchingStory);

                                // Remove the submission from WHAT_CAN_WE_TRY phase that matches subType.id
                                resolvedWhatCanWeTryIds.add(optionId);
                            }
                        }
                    }
                }
            }

            storyDAO.updateStories(updatedStories);
            collaborativeTextDAO.deleteSubmissions(PhasePaths.phasePath(gameSession, WHAT_CAN_WE_TRY), resolvedWhatCanWeTryIds);

            if (gameSession.getGameState() == GameState.HOW_DOES_THIS_RESOLVE_AGAIN) {
                removeEncountersWithNoOptions(gameSession, stories, gameCode);
            }
            // Initialize MAKE_CHOICE_VOTING phase with submissions for each option
            initializeMakeChoiceVotingPhase(gameSession, winningSubmissions);
        } catch (Exception e) {
            System.err.println("Failed to handle HOW_DOES_THIS_RESOLVE: " + e.getMessage());
            e.printStackTrace();
        }
    }

    private void removeEncountersWithNoOptions(GameSession gameSession, List<Story> stories, String gameCode) {
        // Remove encounters whose stories have no option and shift remaining encounters to the left
        GameBoard gameBoard = gameSession.getGameBoard();
        if (gameBoard != null && gameBoard.getDungeonGrid() != null) {
            Set<String> storyIdsWithNoOptions = stories.stream()
                    .filter(story -> story.getOptions() == null || story.getOptions().isEmpty())
                    .map(Story::getStoryId)
                    .collect(Collectors.toSet());

            if (!storyIdsWithNoOptions.isEmpty()) {
                Map<String, Encounter> grid = gameBoard.getDungeonGrid();
                GameBoard shiftedGameBoard = new GameBoard();

                int newIndex = 0;
                for (Map.Entry<String, Encounter> entry : grid.entrySet()) {
                    if (!storyIdsWithNoOptions.contains(entry.getValue().getStoryId())) {
                        shiftedGameBoard.setEncounter(newIndex, 0, entry.getValue());
                        newIndex++;
                    }
                }

                gameBoard.setDungeonGrid(shiftedGameBoard.getDungeonGrid());
                gameSessionDAO.updateDungeonGrid(gameCode, gameBoard);
            }
        }
    }

    private void handleLocationOptionMakeChoiceVoting(GameSession gameSession, List<TextSubmission> winningSubmissions) {
        try {
            if (winningSubmissions.isEmpty()) {
                return;
            }

            Story story = gameSession.getStoryAtCurrentPlayerCoordinates();
            if (story == null) {
                return;
            }

            Location location = story.getLocation();
            if (location == null) {
                return;
            }

            String selectedOptionId = winningSubmissions.getFirst().getSubmissionId();
            location.setSelectedOptionId(selectedOptionId);

            Option selectedOption = location.getOptions() == null ? null : location.getOptions().stream()
                    .filter(o -> o.getOptionId().equals(selectedOptionId))
                    .findFirst().orElse(null);

            List<String> outcomeDisplay = new ArrayList<>();

            if (selectedOption != null && selectedOption.getSuccessResults() != null) {
                List<Trait> newTraits = selectedOption.getSuccessResults().stream()
                        .filter(r -> r.getPlayerStat() != null && r.getPlayerStat().getStatType() != null)
                        .map(r -> new Trait(r.getPlayerStat().getStatType().getLabel(), TraitType.STANDARD))
                        .collect(Collectors.toList());

                String storyPlayerId = story.getPlayerId();
                List<Player> storyPlayer = gameSession.getPlayers().stream()
                        .filter(p -> p.getAuthorId().equals(storyPlayerId))
                        .toList();
                Set<String> updatedPlayerIds = new HashSet<>();

                for (Trait trait : newTraits) {
                    updatedPlayerIds.addAll(applyTraitToPlayers(trait, storyPlayer));
                    outcomeDisplay.add("Visiting " + location.getLabel() + " granted the trait \"" + trait.getTraitLabel() + "\"!");
                }

                gameSessionDAO.updatePlayers(gameSession.getGameCode(), storyPlayer.stream()
                        .filter(player -> updatedPlayerIds.contains(player.getAuthorId()))
                        .toList());
            }

            storyDAO.updateStory(story);

            if (!outcomeDisplay.isEmpty()) {
                ActivePlayerSession activePlayerSession = gameSession.getActivePlayerSession();
                activePlayerSession.setGameCode(gameSession.getGameCode());
                activePlayerSession.setOutcomeDisplay(outcomeDisplay);
                activeSessionDAO.updateActivePlayerSession(activePlayerSession.getGameCode(), activePlayerSession);
            }
        } catch (Exception e) {
            System.err.println("Failed to handle LOCATION_OPTION_MAKE_CHOICE_VOTING: " + e.getMessage());
            e.printStackTrace();
        }
    }

    /**
     * Handles MAKE_CHOICE_VOTING phase: Sets visited to true and selectedOptionId to the winning option
     */
    private void handleMakeChoice(GameSession gameSession, List<TextSubmission> winningSubmissions) {
        try {
            if (winningSubmissions.isEmpty()) {
                return;
            }

            // Get the story at the current encounter
            Story story = gameSession.getStoryAtCurrentPlayerCoordinates();
            if (story == null) {
                return;
            }

            // The winning submission's submissionId is the optionId that was voted for
            TextSubmission winningSubmission = winningSubmissions.getFirst();
            String selectedOptionId = winningSubmission.getSubmissionId();

            // Update the story
            story.setVisited(true);
            story.setSelectedOptionId(selectedOptionId);
            story.setGameCode(gameSession.getGameCode()); // Ensure gameCode is set for updateStory

            initializeMakeOutcomeChoiceVotingPhase(gameSession);
            Option selectedOption = story.getSelectedOption();
            if (selectedOption != null && selectedOption.getOutcomeForks().size() == 1) {
                handleMakeOutcomeChoices(gameSession, selectedOption.getOutcomeForks().stream().map(OutcomeFork::getTextSubmission).toList());
            }
            // Use the DAO's updateStory method
            storyDAO.updateStory(story);
        } catch (Exception e) {
            System.err.println("Failed to handle MAKE_CHOICE_VOTING: " + e.getMessage());
            e.printStackTrace();
        }
    }

    /**
     * Handles NAVIGATE_VOTING phase in streamlined mode: Moves player to next encounter (x++)
     */
    public Encounter navigateToNextCoordinate(GameSession gameSession) {
        try {
            // Get current game session and player coordinates
            GameBoard gameBoard = gameSession.getGameBoard();
            String gameCode = gameSession.getGameCode();
            if (gameBoard == null) {
                System.err.println("Game board not found for game: " + gameCode);
                throw new GameStateException("Game board not found for game in handleNavigationStreamlined: " + gameCode);
            }

            PlayerCoordinates currentCoords = gameBoard.getPlayerCoordinates();
            if (currentCoords == null) {
                System.err.println("Player coordinates not found for game: " + gameCode);
                throw new GameStateException("Player coordinates not found for game in handleNavigationStreamlined: " + gameCode);
            }

            // Increment x coordinate to move to next encounter
            int newX = currentCoords.getxCoordinate() + 1;
            int newY = currentCoords.getyCoordinate();

            // Create new player coordinates
            PlayerCoordinates newCoordinates = new PlayerCoordinates(newX, newY);

            gameSessionDAO.updatePlayerCoordinates(gameSession.getGameCode(), newCoordinates);
            // No phase clearing needed: the next encounter's phases and votes get new paths (PhasePaths).

            Encounter encounter = gameBoard.getEncounter(newX, newY);
            return encounter;
//            if(encounter == null) {
//                return null;
//            } else {
////                return gameSession.getStories().stream()
////                        .filter(story -> story.getStoryId().equals(encounter.getStoryId()))
////                        .toList().stream().findFirst().orElse(null);
//            }
        } catch (Exception e) {
            System.err.println("Failed to handle NAVIGATE_VOTING (streamlined): " + e.getMessage());
            throw e;
        }
    }

    /**
     * Handles NAVIGATE_VOTING phase: Updates player coordinates based on the winning direction
     */
    private void handleNavigation(String gameCode, List<TextSubmission> winningSubmissions) {
        try {
            if (winningSubmissions.isEmpty()) {
                return;
            }

            // Get the winning direction submission
            TextSubmission winningSubmission = winningSubmissions.getFirst();
            String direction = winningSubmission.getSubmissionId();

            // Get current game session and player coordinates
            GameSession gameSession = gameSessionDAO.getGame(gameCode);
            GameBoard gameBoard = gameSession.getGameBoard();
            if (gameBoard == null) {
                System.err.println("Game board not found for game: " + gameCode);
                return;
            }

            PlayerCoordinates currentCoords = gameBoard.getPlayerCoordinates();
            if (currentCoords == null) {
                System.err.println("Player coordinates not found for game: " + gameCode);
                return;
            }

            // Calculate new coordinates based on direction
            int newX = currentCoords.getxCoordinate();
            int newY = currentCoords.getyCoordinate();

            switch (direction) {
                case "NORTH" -> newY += 1;  // Move north: y increases
                case "SOUTH" -> newY -= 1;  // Move south: y decreases
                case "EAST" -> newX += 1;   // Move east: x increases
                case "WEST" -> newX -= 1;    // Move west: x decreases
                default -> {
                    System.err.println("Unknown direction: " + direction);
                    return;
                }
            }

            // Create new player coordinates
            PlayerCoordinates newCoordinates = new PlayerCoordinates(newX, newY);

            // Update player coordinates via DAO
            gameSessionDAO.updatePlayerCoordinates(gameCode, newCoordinates);

        } catch (Exception e) {
            System.err.println("Failed to handle NAVIGATE_VOTING: " + e.getMessage());
            e.printStackTrace();
        }
    }

    /**
     * Initializes the MAKE_CHOICE_VOTING phase with submissions based on winning submissions from HOW_DOES_THIS_RESOLVE
     * Each submission uses outcomeType (optionId) as submissionId and has new timestamps
     */
    private void initializeMakeChoiceVotingPhase(GameSession gameSession, List<TextSubmission> winningSubmissions) {
        try {
            if (winningSubmissions == null || winningSubmissions.isEmpty()) {
                System.err.println("No winning submissions found for MAKE_CHOICE_VOTING initialization");
                return;
            }

            List<TextSubmission> optionSubmissions = new ArrayList<>();
            for (TextSubmission winningSubmission : winningSubmissions) {
                if (winningSubmission.getOutcomeType() == null || winningSubmission.getOutcomeType().isEmpty()) {
                    continue;
                }

                TextSubmission submission = new TextSubmission();
                submission.setSubmissionId(winningSubmission.getOutcomeType());
                submission.setAuthorId(winningSubmission.getAuthorId());
                submission.setOriginalText(winningSubmission.getOriginalText());
                submission.setCurrentText(winningSubmission.getCurrentText());
                submission.setCreatedAt(Timestamp.now());
                submission.setLastModified(Timestamp.now());
                submission.setOutcomeType(winningSubmission.getOutcomeType());
                
                if (winningSubmission.getAdditions() != null) {
                    submission.setAdditions(new ArrayList<>(winningSubmission.getAdditions()));
                }

                optionSubmissions.add(submission);
            }
            putPhaseSubmissions(gameSession, MAKE_CHOICE_VOTING, optionSubmissions);
        } catch (Exception e) {
            System.err.println("Failed to initialize MAKE_CHOICE_VOTING phase: " + e.getMessage());
            e.printStackTrace();
        }
    }

    /**
     * Initializes the MAKE_OUTCOME_CHOICE_VOTING phase with submissions based on winning submissions from HOW_DOES_THIS_RESOLVE
     * Each submission uses outcomeType (optionId) as submissionId and has new timestamps
     */
    public void initializeMakeOutcomeChoiceVotingPhase(GameSession gameSession) {
        try {
            Story story = gameSession.getStoryAtCurrentPlayerCoordinates();
            Option selectedOption = story.getSelectedOption();
            if (selectedOption == null || selectedOption.getOutcomeForks() == null || selectedOption.getOutcomeForks().isEmpty()) {
                System.err.println("No forks found for selectedOption in MAKE_OUTCOME_CHOICE_VOTING initialization");
                return;
            }
            // GameSessionHelper skips MAKE_OUTCOME_CHOICE_VOTING unless there are 2+ forks. A lone fork
            // (e.g. every round-0 option) can have a TextSubmission with no submissionId, which can't
            // be a Firestore document ID.
            if (selectedOption.getOutcomeForks().size() < 2) {
                return;
            }

            putPhaseSubmissions(gameSession, MAKE_OUTCOME_CHOICE_VOTING,
                    selectedOption.getOutcomeForks().stream().map(OutcomeFork::getTextSubmission).toList());
        } catch (Exception e) {
            System.err.println("Failed to initialize MAKE_OUTCOME_CHOICE_VOTING phase: " + e.getMessage());
            e.printStackTrace();
        }
    }

    public void initializeMakePartnerChoiceVoting(String gameCode) {
        try {
            GameSession gameSession = gameSessionDAO.getGame(gameCode);
            List<Player> players = gameSession.getPlayers();
            if (players == null || players.isEmpty()) return;

            // One submission per player, keyed by player ID, in this encounter's phase (PhasePaths).
            List<TextSubmission> playerSubmissions = new ArrayList<>();
            for (Player player : players) {
                TextSubmission submission = new TextSubmission();
                submission.setSubmissionId(player.getAuthorId());
                submission.setCurrentText(player.getDisplayName());
                submission.setAuthorId(player.getAuthorId());
                submission.setCreatedAt(Timestamp.now());
                submission.setLastModified(Timestamp.now());
                playerSubmissions.add(submission);
            }
            putPhaseSubmissions(gameSession, MAKE_PARTNER_CHOICE_VOTING, playerSubmissions);
        } catch (Exception e) {
            System.err.println("Failed to initialize MAKE_PARTNER_CHOICE_VOTING phase: " + e.getMessage());
            e.printStackTrace();
            throw new GameStateException("Failed to initialize MAKE_PARTNER_CHOICE_VOTING phase", e);
        }
    }

    public void initializeAcceptPartnerChoiceVoting(GameSession gameSession) {
        initializeAcceptPartnerChoiceVoting(gameSession, loadPhase(gameSession, MAKE_PARTNER_CHOICE_VOTING));
    }

    /**
     * @param makePartnerPhase this encounter's MAKE_PARTNER_CHOICE_VOTING phase, already loaded with its votes
     */
    public void initializeAcceptPartnerChoiceVoting(GameSession gameSession, CollaborativeTextPhase makePartnerPhase) {
        try {

            Set<String> votedForIds = makePartnerPhase.getPlayerVotes().values().stream()
                    .flatMap(List::stream)
                    .map(PlayerVote::getSubmissionId)
                    .collect(Collectors.toSet());

            List<TextSubmission> votedForSubmissions = makePartnerPhase.getSubmissions().stream()
                    .filter(submission -> votedForIds.contains(submission.getSubmissionId()))
                    .toList();
            putPhaseSubmissions(gameSession, ACCEPT_PARTNER_CHOICE_VOTING, votedForSubmissions);
        } catch (Exception e) {
            System.err.println("Failed to initialize ACCEPT_PARTNER_CHOICE_VOTING phase: " + e.getMessage());
            e.printStackTrace();
        }
    }

    private void handleAcceptPartnerChoiceVoting(GameSession gameSession, List<TextSubmission> winningSubmissions) {
        try {
            if (winningSubmissions.isEmpty()) return;

            String winnerPlayerId = winningSubmissions.getFirst().getSubmissionId();
            Story story = gameSession.getStoryAtCurrentPlayerCoordinates();
            if (story == null) return;

            // Both partnered stories, written together below
            List<Story> updatedStories = new ArrayList<>();
            List<String> partnerIds = story.getPartnerIds();
            if (!partnerIds.contains(winnerPlayerId)) {
                partnerIds.add(winnerPlayerId);
                story.setPartnerIds(partnerIds);
                updatedStories.add(story);
            }

            // Also add story.playerId as a partner on the winner's story at the same location
            String storyPlayerId = story.getPlayerId();
            String locationId = story.getLocation() != null ? story.getLocation().getId() : null;
            if (locationId != null) {
                Optional<Story> storyOptional = gameSession.getStories().stream()
                        .filter(s -> winnerPlayerId.equals(s.getPlayerId())
                                && s.getLocation() != null
                                && locationId.equals(s.getLocation().getId()))
                        .findFirst();

                storyOptional
                        .ifPresent(partnerStory -> {
                            List<String> partnerStoryPartnerIds = partnerStory.getPartnerIds();
                            if (!partnerStoryPartnerIds.contains(storyPlayerId)) {
                                partnerStoryPartnerIds.add(storyPlayerId);
                                partnerStory.setPartnerIds(partnerStoryPartnerIds);
                                updatedStories.add(partnerStory);
                            }
                        });
            }
            storyDAO.updateStories(updatedStories);
            addRelationshipTraitsToPlayers(gameSession, winnerPlayerId, storyPlayerId);
        } catch (Exception e) {
            System.err.println("Failed to handle ACCEPT_PARTNER_CHOICE_VOTING: " + e.getMessage());
            e.printStackTrace();
        }
    }

    private void addRelationshipTraitsToPlayers(GameSession gameSession, String winnerPlayerId, String storyPlayerId) {
        Optional<Player> partneredPlayerOpt = gameSession.getPlayers().stream()
                .filter(p -> p.getAuthorId().equals(winnerPlayerId)).findFirst();
        Optional<Player> storyPlayerOpt = gameSession.getPlayers().stream()
                .filter(p -> p.getAuthorId().equals(storyPlayerId)).findFirst();

        if (partneredPlayerOpt.isPresent() && storyPlayerOpt.isPresent()) {
            Player partneredPlayer = partneredPlayerOpt.get();
            Player storyPlayer = storyPlayerOpt.get();
            String partnerId = winnerPlayerId + storyPlayerId;

            String relationshipLabel = "partner ";
            if (partneredPlayer.getTraits().stream().anyMatch(t -> t.getTraitId().equals(partnerId))) {
                relationshipLabel = "besties ";
            }

            applyTraitToPlayers(new Trait(partnerId, relationshipLabel + "(" + storyPlayer.getUserName() + ")",  TraitType.RELATIONSHIP), List.of(partneredPlayer));
            applyTraitToPlayers(new Trait(partnerId, relationshipLabel + "(" + partneredPlayer.getUserName() + ")",  TraitType.RELATIONSHIP), List.of(storyPlayer));
            gameSessionDAO.updatePlayers(gameSession.getGameCode(), List.of(partneredPlayer, storyPlayer));
        }
    }

    /**
     * Creates a PlayerStat entry for WHAT_DO_WE_FEAR phase
     */
    private void createPlayerStatForFearPhase(String gameCode, TextSubmission winningSubmission) {
        try {
            // Get the game session to access the adventure map
            GameSession gameSession = gameReadHelper.getGameWithMap(gameCode);
            if (gameSession.getAdventureMap() == null) {
                gameSession.setAdventureMap(new AdventureMap());
            }

            // Create a StatType for the fear entity
            StatType fearStatType = new StatType();
            fearStatType.setLabel("favor");
            fearStatType.setFavorType(true);
            fearStatType.setFavorEntity(winningSubmission.getCurrentText());

            // Add to the adventure map's player stats
            if (gameSession.getAdventureMap().getStatTypes() == null) {
                gameSession.getAdventureMap().setStatTypes(new ArrayList<>());
            }

            List<String> existingStatTypeLabels = gameSession.getAdventureMap().getStatTypes().stream().map(StatType::getFavorEntity).toList();
            if (existingStatTypeLabels.contains(fearStatType.getFavorEntity())) {
                return;
            }

            adventureMapDAO.addStatTypes(gameSession.getGameCode(), List.of(fearStatType));
        } catch (Exception e) {
            System.err.println("Failed to create PlayerStat for WHAT_DO_WE_FEAR: " + e.getMessage());
        }
    }

    /**
     * Creates PlayerStat entries for WHAT_ARE_WE_CAPABLE_OF phase (top 6)
     */
    private void createPlayerStatsForCapablePhase(String gameCode, List<TextSubmission> winningSubmissions) {
        try {
            // Get the game session to access the adventure map
            GameSession gameSession = gameReadHelper.getGameWithMap(gameCode);
            if (gameSession.getAdventureMap() == null) {
                gameSession.setAdventureMap(new AdventureMap());
            }

            // Create PlayerStat entries for each winning submission
            if (gameSession.getAdventureMap().getStatTypes() == null) {
                gameSession.getAdventureMap().setStatTypes(new ArrayList<>());
            }

            List<StatType> statTypes = new ArrayList<>();
            List<String> existingStatTypeLabels = gameSession.getAdventureMap().getStatTypes().stream().map(StatType::getLabel).toList();
            for (TextSubmission submission : winningSubmissions) {
                StatType capableStatType = new StatType();
                capableStatType.setLabel(submission.getCurrentText());
                capableStatType.setFavorType(false);
                capableStatType.setFavorEntity("");
                if (!existingStatTypeLabels.contains(submission.getCurrentText())) {
                    statTypes.add(capableStatType);
                }
            }

            // Update the game session
            adventureMapDAO.addStatTypes(gameSession.getGameCode(), statTypes);
        } catch (Exception e) {
            System.err.println("Failed to create PlayerStats for WHAT_ARE_WE_CAPABLE_OF: " + e.getMessage());
        }
    }

    public List<RepercussionTypeOption> getPlayerRepercussionTypes(String gameCode, String authorId) {
        GameSession gameSession = gameSessionDAO.getGame(gameCode);
        Player player = gameSession.getPlayers().stream()
                .filter(p -> p.getAuthorId().equals(authorId))
                .findFirst()
                .orElse(null);
        if (player == null || player.getPlayerClass() == null) {
            return new ArrayList<>();
        }
        List<String> repercussionTypeNames = player.getPlayerClass().getRepercussionTypes();
        if (repercussionTypeNames == null) {
            return new ArrayList<>();
        }
        return repercussionTypeNames.stream()
                .map(name -> {
                    try {
                        RepercussionType rt = RepercussionType.valueOf(name);
                        return new RepercussionTypeOption(rt.name, rt.label, rt.instruction, rt.description, rt.color);
                    } catch (IllegalArgumentException e) {
                        return null;
                    }
                })
                .filter(rt -> rt != null)
                .collect(Collectors.toList());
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

        Story storyToIterateOn = gameReadHelper.getCurrentEncounterStory(gameSession);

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
                        30
                );
            } else {
                int maxCharacterLimit = gameState == WRITE_EPILOGUES ? 250 : 150;
                String contributionPhaseInstruction =
                            "Players are adding to each other's submissions! Submit your writing to start using your player class ability on your friends' ideas!";
                // SHARE_TEXT mode
                if (gameState == GameState.WHAT_WILL_BECOME_OF_US) {
                    return new CollaborativePhaseTypeInstructions(
                            "Your friends will help, but each of us starts with a different prompt for this one!",
                            contributionPhaseInstruction,
                            maxCharacterLimit
                    );
                } else {
                    return new CollaborativePhaseTypeInstructions(
                            "Submit your text so that others can add to it! Don't worry about thinking too hard about what you say. Your friends will help!",
                            contributionPhaseInstruction,
                            maxCharacterLimit
                    );
                }
            }
        }

        // For VOTING and WINNING phases, return empty string (instructions are in phaseInstructions)
        return CollaborativePhaseTypeInstructions.empty();
    }

    /**
     * Gets all encounterLabels from the AdventureMap for streamlined mode.
     * @param gameCode The game code
     * @return List of encounterLabels
     */
    public List<EncounterLabel> getEncounterLabels(String gameCode) {
        try {
            GameSession gameSession = gameReadHelper.getGameWithMap(gameCode);
            AdventureMap adventureMap = gameSession.getAdventureMap();
            if (adventureMap == null || adventureMap.getEncounterLabels() == null) {
                return new ArrayList<>();
            }
            return adventureMap.getEncounterLabels();
        } catch (Exception e) {
            System.err.println("Failed to get encounterLabels: " + e.getMessage());
            return new ArrayList<>();
        }
    }


    /**
     * Gets outcome types based on the current game phase.
     * For WHAT_HAPPENS_HERE phase, returns encounterLabels as OutcomeType objects.
     * For HOW_DOES_THIS_RESOLVE phase, returns options as OutcomeType objects.
     * For WHAT_CAN_WE_TRY phase, returns a story distributed to the player based on their index.
     * @param gameCode The game code
     * @param playerId The player ID for distribution logic
     * @return List of OutcomeType objects
     */
    public List<OutcomeType> getOutcomeTypes(String gameCode, String playerId) {
        try {
            GameSession gameSession = getGameSession(gameCode);
            GameState phaseId = gameSession.getGameState().getPhaseId();

            if (phaseId == GameState.SET_ENCOUNTERS) {
                boolean locationVoting = featureFlagHelper.getFlagValue("locationVoting");
                if (!locationVoting) return new ArrayList<>();
                List<TextSubmission> submissions = getPhaseSubmissions(gameSession, LOCATION_VOTING);
                if (submissions.isEmpty()) {
                    return new ArrayList<>();
                }
                List<Player> players = gameSession.getPlayers();
                int playerIndex = -1;
                for (int i = 0; i < players.size(); i++) {
                    if (players.get(i).getAuthorId().equals(playerId)) {
                        playerIndex = i;
                        break;
                    }
                }
                if (playerIndex == -1) return new ArrayList<>();
                TextSubmission assigned = submissions.get((playerIndex + 1) % submissions.size());
                return Collections.singletonList(new OutcomeType(assigned.getSubmissionId(), assigned.getCurrentText()));
            } else if (phaseId == GameState.WHAT_HAPPENS_HERE) {
                if (gameSession.getRoundNumber() == 1) {
                    List<EncounterLabel> encounterLabels = getEncounterLabels(gameCode);
                    boolean locationVoting = featureFlagHelper.getFlagValue("locationVoting");
                    if (locationVoting) {
                        return distributeEncounterLabelsByLocation(playerId, gameSession, encounterLabels, null);
                    }
                    List<EncounterLabel> playerAssignedEncounterLabels = distributeEncounterLabels(playerId, gameSession, phaseId.getOutcomeTypeOffset(gameSession.getPlayers().size()), encounterLabels);
                    return buildOutcomeTypesFromEncounters(playerAssignedEncounterLabels, null);
                } else {
                    // Get encounter labels distributed to this player
                    List<EncounterLabel> allEncounterLabels = getEncounterLabels(gameCode);
                    boolean locationVotingRound2 = featureFlagHelper.getFlagValue("locationVoting");
                    if (locationVotingRound2) {
                        Story prequelStory = gameSession.getStories().stream()
                                .filter(story -> story.isVisited()
                                        && story.getEncounterLabel() != null
                                        && playerId.equals(story.getAuthorId())
                                        && !hasNonSpreadRepercussions(story))
                                .findFirst()
                                .orElse(null);
                        return distributeEncounterLabelsByLocation(playerId, gameSession, allEncounterLabels, prequelStory);
                    }

                    List<EncounterLabel> assignedPlayerEncounterLabels = distributeEncounterLabels(playerId, gameSession, phaseId.getOutcomeTypeOffset(gameSession.getPlayers().size()), allEncounterLabels);

                    // Non-locationVoting round 2: filter out used encounter labels and find prequel
                    Set<String> assignedLabelIds = assignedPlayerEncounterLabels.stream()
                            .map(EncounterLabel::getEncounterId)
                            .collect(Collectors.toSet());

                    Story assignedStory = findAssignedPrequelStory(gameSession, assignedLabelIds);

                    Set<String> usedEncounterLabelIds = gameSession.getStories().stream()
                            .filter(story -> story.isVisited()
                                    && story.getEncounterLabel() != null
                                    && assignedLabelIds.contains(story.getEncounterLabel().getEncounterId())
                                    && (assignedStory == null || !story.getStoryId().equals(assignedStory.getStoryId())))
                            .map(story -> story.getEncounterLabel().getEncounterId())
                            .collect(Collectors.toSet());

                    List<EncounterLabel> availableEncounterLabels = assignedPlayerEncounterLabels.stream()
                            .filter(label -> !usedEncounterLabelIds.contains(label.getEncounterId()))
                            .toList();

                    return buildOutcomeTypesFromEncounters(availableEncounterLabels, assignedStory);
                }
            } else if (phaseId == WHAT_CAN_WE_TRY) {
                StoryDistributionContext nextPlayerStoryContext = outcomeTypeHelper.distributeStoriesToPlayer(gameSession, playerId, 1);
                int nextNextOffset = phaseId.getOutcomeTypeOffset(gameSession.getPlayers().size());
                StoryDistributionContext nextNextPlayerStoryContext = outcomeTypeHelper.distributeStoriesToPlayer(gameSession, playerId, nextNextOffset);
                List<OutcomeType> allStories = nextPlayerStoryContext.assignedStories();
                allStories.addAll(nextNextPlayerStoryContext.assignedStories());
                return allStories;
            } else if (phaseId == GameState.HOW_DOES_THIS_RESOLVE || phaseId == GameState.HOW_DOES_THIS_RESOLVE_AGAIN) {
                int offsetValue = phaseId.getOutcomeTypeOffset(gameSession.getPlayers().size());

                // Get assigned story (only one story per player for this phase)
                StoryDistributionContext storyContext = outcomeTypeHelper.distributeStoriesToPlayer(gameSession, playerId, offsetValue);
                List<OutcomeType> assignedStories = storyContext.assignedStories();

                if (assignedStories.isEmpty()) {
                    return new ArrayList<>();
                }

                // Get the assigned story ID and prompt (first story from the list)
                OutcomeType assignedStoryOutcomeType = assignedStories.getFirst();
                String assignedStoryId = assignedStoryOutcomeType.getId();
                String storyPrompt = assignedStoryOutcomeType.getLabel();

                // Build trait options from players associated with this story
                List<OutcomeType> traitSubTypes = buildTraitSubTypes(storyContext, assignedStoryId, gameSession);

                // Get WHAT_CAN_WE_TRY submissions to count related submissions per story
                List<TextSubmission> whatCanWeTrySubmissions = getPhaseSubmissions(gameSession, WHAT_CAN_WE_TRY);

                // Get submissions related to the assigned story
                List<TextSubmission> relatedSubmissions = whatCanWeTrySubmissions.stream()
                        .filter(submission -> {
                            if (submission.getOutcomeTypeWithLabel() == null) {
                                return false;
                            }
                            String outcomeTypeId = submission.getOutcomeTypeWithLabel().getId();
                            return outcomeTypeId != null && outcomeTypeId.equals(assignedStoryId);
                        })
                        .sorted(Comparator.comparing(TextSubmission::getCreatedAt))
                        .toList();

                // Team-up options are for the story's owner (who resolves it), not the player writing them
                String storyOwnerId = storyContext.sortedStories().stream()
                        .filter(s -> s.getStoryId().equals(assignedStoryId))
                        .map(Story::getPlayerId)
                        .findFirst().orElse(null);
                List<OutcomeType> teamUpPlayers = getPlayerAtTheSameLocationOutcomeTypes(storyOwnerId, gameSession);

                if (relatedSubmissions.isEmpty()) {
                    List<OutcomeType> preCanned = createPreCannedOptions(assignedStoryId, storyPrompt);
                    preCanned.getFirst().getSubTypes().addAll(traitSubTypes);
                    preCanned.getFirst().getSubTypes().addAll(teamUpPlayers);

                    OutcomeType assignedStory = storyContext.assignedStories().getFirst();
                    if (assignedStory != null && assignedStory.getAssignedPlayerId() != null) {
                        preCanned.getFirst().setAssignedPlayerId(assignedStory.getAssignedPlayerId());
                    }
                    preCanned.getFirst().setHeaders(assignedStoryOutcomeType.getHeaders());
                    return preCanned;
                }

                // Player has unique story assignment - return all related submissions as subTypes
                List<OutcomeType> allSubTypes = new ArrayList<>(relatedSubmissions.stream()
                        .map(submission -> new OutcomeType(
                            submission.getSubmissionId(),
                            submission.getCurrentText()
                        ))
                        .toList());
                allSubTypes.addAll(traitSubTypes);
                allSubTypes.addAll(teamUpPlayers);

                assignedStoryOutcomeType.setSubTypes(allSubTypes);
                return List.of(assignedStoryOutcomeType);
            } else if (phaseId == GameState.DEFINING_TRAITS_VOTING) {
                Player player = gameSession.getPlayers().stream()
                        .filter(p -> p.getAuthorId().equals(playerId))
                        .findFirst().orElse(null);
                if (player == null || player.getTraits() == null) return new ArrayList<>();
                List<Story> allStories = gameSession.getStories() == null ? List.of() : gameSession.getStories();

                Map<String, Location> traitIdToLocation = new HashMap<>();
                Map<String, Story> traitIdToStory = new HashMap<>();

                for (Story story : allStories) {
                    if (story.getLocation() != null && story.getLocation().getTraits() != null) {
                        for (Trait locationTrait : story.getLocation().getTraits()) {
                            String traitId = locationTrait.getTraitId();
                            if (!traitIdToLocation.containsKey(traitId) && !traitIdToStory.containsKey(traitId)) {
                                traitIdToLocation.put(traitId, story.getLocation());
                            }
                        }
                    }

                    Option selectedOption = story.getSelectedOption();
                    if (selectedOption != null) {
                        OutcomeFork selectedFork = selectedOption.getSelectedOutcomeFork();
                        if (selectedFork != null && selectedFork.getRepercussions() != null) {
                            for (Repercussion repercussion : selectedFork.getRepercussions()) {
                                String traitId = repercussion.getRepercussionId();
                                if (!traitIdToLocation.containsKey(traitId) && !traitIdToStory.containsKey(traitId)) {
                                    traitIdToStory.put(traitId, story);
                                }
                            }
                        }
                    }
                }

                return player.getTraits().stream()
                        .filter(trait -> trait.getTraitType() != null
                                && !trait.getTraitType().equals(TraitType.DESTINY)
                        )
                        .map(trait -> {
                            OutcomeType ot = new OutcomeType(trait.getTraitId(), trait.getTraitLabel());
                            String traitId = trait.getTraitId();

                            Location location = traitIdToLocation.get(traitId);
                            if (location != null) {
                                ot.setClarifier(location.getId());
                                ot.getHeaders().add(new Header("from location: " + location.getLabel(), "#8ecd90"));
                            } else if (traitIdToStory.containsKey(traitId)) {
                                ot.setClarifier(traitIdToStory.get(traitId).getStoryId());
                            }
                            Header traitHeader = new Header(trait.getTraitType().getName(), trait.getTraitType().getColor());
                            ot.getHeaders().add(traitHeader);
                            return ot;
                        })
                        .collect(Collectors.toList());
            } else if (phaseId == GameState.WRITE_EPILOGUES){
                int offsetValue = phaseId.getOutcomeTypeOffset(gameSession.getPlayers().size());
                PlayerSortResult playerSortResult = OutcomeTypeHelper.getPlayerAssignment(gameSession, playerId, offsetValue);

                Player assignedPlayer = playerSortResult.getAssignedAuthor();
                List<DefiningTrait> definingTraits = assignedPlayer.getDefiningTraits();

                List<OutcomeType> outcomeTypes;
                if (definingTraits != null && !definingTraits.isEmpty()) {
                    outcomeTypes = definingTraits.stream()
                            .map(dt -> {
                                Optional<Trait> matchingTraitOpt = assignedPlayer.getTraits().stream().filter(t -> t.getTraitLabel().equals(dt.getTraitName())).findFirst();

                                String traitTypeLabel = "";

                                if (matchingTraitOpt.isPresent()) {
                                    Trait matchingTrait = matchingTraitOpt.get();
                                    if (matchingTrait.getTraitType() != null && matchingTrait.getTraitType().getName() != null) {
                                        traitTypeLabel = " " + matchingTrait.getTraitType().getName();
                                    }
                                }

                                OutcomeType ot = new OutcomeType(dt.getTraitName(), dt.getType().toLowerCase() +  traitTypeLabel + ": " + dt.getTraitName());
                                ot.setClarifier(dt.getSourceStoryId());
                                return ot;
                            })
                            .collect(Collectors.toList());
                } else {
                    // Fall back to visited stories if no defining traits set
                    List<Story> assignedStories = gameSession.getStories().stream().filter(story -> story.isVisited()
                            && story.getPlayerIds().contains(assignedPlayer.getAuthorId())).toList();
                    outcomeTypes = assignedStories.stream()
                            .map(CollaborativeTextHelper::convertToOutcomeType)
                            .filter(Objects::nonNull).collect(Collectors.toList());
                }
                OutcomeType playerOutcome = new OutcomeType(
                        assignedPlayer.getAuthorId(),
                        assignedPlayer.getDisplayName()
                );
                playerOutcome.setSubTypes(outcomeTypes);
                return List.of(playerOutcome);
            } else {
                return new ArrayList<>();
            }
        } catch (Exception e) {
            System.err.println("Failed to get outcome types: " + e.getMessage());
            return new ArrayList<>();
        }
    }

    private static List<OutcomeType> getPlayerAtTheSameLocationOutcomeTypes(String storyOwnerId, GameSession gameSession) {
        Player player = gameSession.getPlayers().stream()
                .filter(owner -> owner.getAuthorId().equals(storyOwnerId)).toList().stream().findFirst().orElse(null);
        if (player != null && player.getSelectedLocationId() != null) {
            List<Player> playersAtTheSameLocation = gameSession.getPlayers().stream()
                    .filter(otherPlayer -> !otherPlayer.getAuthorId().equals(storyOwnerId)
                            && otherPlayer.getSelectedLocationId() != null
                            && otherPlayer.getSelectedLocationId().equals(player.getSelectedLocationId()))
                    .toList();
            if (!playersAtTheSameLocation.isEmpty()) {
                return playersAtTheSameLocation.stream()
                        .map(playerAtTheSameLocation ->
                                new OutcomeType(
                                    playerAtTheSameLocation.getAuthorId(),
                                    "Team up with " + playerAtTheSameLocation.getDisplayName()
                                )
                        ).toList();
            }
        }
        return new ArrayList<>();
    }

    private static @NonNull List<EncounterLabel> getUnusedAssignedEncounterLabels(List<EncounterLabel> assignedPlayerEncounterLabels, List<Story> existingStories) {
        Set<String> assignedLabelIds = assignedPlayerEncounterLabels.stream()
                .map(EncounterLabel::getEncounterId)
                .collect(Collectors.toSet());

        Set<String> usedEncounterLabelIds = existingStories.stream()
                .filter(story -> story.isVisited()
                        && story.getEncounterLabel() != null
                        && assignedLabelIds.contains(story.getEncounterLabel().getEncounterId()))
                .map(story -> story.getEncounterLabel().getEncounterId())
                .collect(Collectors.toSet());

        return assignedPlayerEncounterLabels.stream()
                .filter(label -> !usedEncounterLabelIds.contains(label.getEncounterId()))
                .collect(Collectors.toList());
    }

    private static OutcomeType convertToOutcomeType(Story story) {
        EncounterLabel encounterLabel = story.getEncounterLabel();
        Option selectedOption = story.getSelectedOption();
        if (selectedOption == null) {
            return null;
        }

        OutcomeType encounterOutcomeType = new OutcomeType(encounterLabel.getEncounterId(), encounterLabel.getEncounterLabel());
        OutcomeType storyOutcomeType =  new OutcomeType(story.getStoryId(), story.getPrompt());
        OutcomeType optionOutcomeType = getOptionOutcomeType(selectedOption);
        storyOutcomeType.setSubTypes(List.of(optionOutcomeType));
        encounterOutcomeType.setSubTypes(List.of(storyOutcomeType));
        return encounterOutcomeType;
    }

    private static @NonNull OutcomeType getOptionOutcomeType(Option selectedOption) {
        OutcomeType optionOutcomeType = new OutcomeType(selectedOption.getOptionId(), selectedOption.getOptionText());
        OutcomeType forkOutcomeType = new OutcomeType(selectedOption.getSelectedForkId(), selectedOption.getSuccessText());

        OutcomeFork selectedOutcomeFork = selectedOption.getSelectedOutcomeFork();
        if (selectedOutcomeFork != null) {
            forkOutcomeType = new OutcomeType(selectedOutcomeFork.getTextSubmission().getSubmissionId(), selectedOutcomeFork.getTextSubmission().getCurrentText());
        }

        optionOutcomeType.setSubTypes(List.of(forkOutcomeType));
        return optionOutcomeType;
    }

    private static @Nullable Story findAssignedPrequelStory(GameSession gameSession, Set<String> assignedLabelIds) {
        List<Story> visitedStoriesAtPlayerEncounters = gameSession.getStories().stream()
                .filter(story -> story.isVisited()
                        && story.getEncounterLabel() != null
                        && assignedLabelIds.contains(story.getEncounterLabel().getEncounterId()))
                .toList();

        return visitedStoriesAtPlayerEncounters.stream()
                .filter(story -> !hasNonSpreadRepercussions(story))
                .findFirst()
                .orElse(null);
    }

    private static boolean hasNonSpreadRepercussions(Story story) {
        OutcomeFork fork = story.getSelectedOption() != null
                ? story.getSelectedOption().getSelectedOutcomeFork() : null;

        if (fork == null || fork.getRepercussions() == null) {
            return false;
        }
        return fork.getRepercussions().stream()
                .anyMatch(r -> !r.getRepercussionType().equals(RepercussionType.ALL_PLAYERS.getName()));
    }

    /**
     * Builds OutcomeTypes where each encounter label is nested as a subType under the player's
     * selected location as the parent OutcomeType. The prequel story (if any) is placed first
     * with its storyId as the location parent's clarifier so the submission flow can carry the
     * prequelStoryId through the parent's clarifier field.
     */
    private @NonNull List<OutcomeType> buildLocationWrappedOutcomeTypes(
            Player assignedPlayer, List<EncounterLabel> encounterLabels, AdventureMap adventureMap, Story prequelStory) {
        String locationId = assignedPlayer != null ? assignedPlayer.getSelectedLocationId() : null;
        Location selectedLocation = (locationId != null && adventureMap != null && adventureMap.getLocations() != null)
                ? adventureMap.getLocations().stream().filter(l -> l.getId().equals(locationId)).findFirst().orElse(null)
                : null;
        String locationLabel = selectedLocation != null ? selectedLocation.getLabel() : "";
        String effectiveLocationId = locationId != null && !locationId.isEmpty() ? locationId : UUID.randomUUID().toString();
        OutcomeType locationParent = new OutcomeType(effectiveLocationId, locationLabel);

        if (prequelStory != null) {
            EncounterLabel prequelLabel = prequelStory.getEncounterLabel();
            OutcomeType encounterSubType = new OutcomeType(prequelLabel.getEncounterId(), prequelLabel.getEncounterLabel(), prequelStory.getStoryId(), new ArrayList<>());
            locationParent.getSubTypes().add(encounterSubType);
        }

        for (EncounterLabel label : encounterLabels) {
            OutcomeType encounterSubType = new OutcomeType(label.getEncounterId(), label.getEncounterLabel());
            locationParent.getSubTypes().add(encounterSubType);
        }

        if (locationParent.getSubTypes().size() < 2) {
            List<String> preCannedEncounterLabels = getPreCannedEncounterLabels();
            Collections.shuffle(preCannedEncounterLabels);
            preCannedEncounterLabels.subList(0, Math.min(3, preCannedEncounterLabels.size()))
                    .forEach(l -> locationParent.getSubTypes().add(new OutcomeType(UUID.randomUUID().toString(), l)));
        }

        return List.of(locationParent);
    }

    private static @NonNull List<OutcomeType> buildOutcomeTypesFromEncounters(List<EncounterLabel> availableEncounterLabels, Story assignedStory) {
        List<OutcomeType> availableEncounterOutcomeTypes = new ArrayList<>();
        if (assignedStory != null) {
            EncounterLabel assignedStoryEncounter = assignedStory.getEncounterLabel();
            availableEncounterOutcomeTypes.add(new OutcomeType(assignedStoryEncounter.getEncounterId(),
                    assignedStoryEncounter.getEncounterLabel(),
                    assignedStory.getStoryId(),
                    new ArrayList<>()
            ));
        }
        availableEncounterOutcomeTypes.addAll(availableEncounterLabels.stream()
                .map(label -> new OutcomeType(label.getEncounterId(), label.getEncounterLabel())).toList());

        if (availableEncounterOutcomeTypes.size() < 2) {
            List<String> preCannedEncounterLabels = getPreCannedEncounterLabels();
            Collections.shuffle(preCannedEncounterLabels);
            List<String> randomEncounterLabels = preCannedEncounterLabels.subList(0, Math.min(3, preCannedEncounterLabels.size()));
            availableEncounterOutcomeTypes.addAll(
                    randomEncounterLabels.stream().map(
                    label -> new OutcomeType(UUID.randomUUID().toString(), label)).toList()
            );
        }
        return availableEncounterOutcomeTypes;
    }

    private static @NonNull List<EncounterLabel> distributeEncounterLabels(String playerId, GameSession gameSession, int offsetValue, List<EncounterLabel> encounterLabels) {
        PlayerSortResult playerSortResult = OutcomeTypeHelper.getPlayerAssignment(gameSession, playerId, offsetValue);

        return encounterLabels.stream()
                .filter(encounterLabel -> encounterLabel.getTextSubmission()
                        .getAuthorId().equals(playerSortResult.getAssignedAuthor().getAuthorId())).toList();
    }

    /**
     * Distributes encounter labels to a player based on the location chosen by their offset-assigned player.
     * Uses getPlayerAssignment to identify which player this author is writing for, then filters labels
     * to that player's selectedLocationId. Among all players assigned to write about the same location,
     * distributes by rank (sorted by joinedAt) modulo the number of labels at that location.
     */
    private @NonNull List<OutcomeType> distributeEncounterLabelsByLocation(
            String playerId, GameSession gameSession, List<EncounterLabel> allEncounterLabels, Story prequelStory) {

        int offsetValue = gameSession.getGameState().getPhaseId().getOutcomeTypeOffset(gameSession.getPlayers().size());
        PlayerSortResult playerSortResult = OutcomeTypeHelper.getPlayerAssignment(gameSession, playerId, offsetValue);
        Player assignedPlayer = playerSortResult.getAssignedAuthor();

        if (assignedPlayer.getSelectedLocationId() == null || assignedPlayer.getSelectedLocationId().isEmpty()) {
            return new ArrayList<>();
        }

        String locationId = assignedPlayer.getSelectedLocationId();

        // Encounter labels at the assigned player's location, sorted by encounterId for consistent ordering
        List<EncounterLabel> locationLabels = allEncounterLabels.stream()
                .filter(el -> locationId.equals(el.getLocationId()))
                .sorted(Comparator.comparing(EncounterLabel::getEncounterId))
                .toList();

        // Players writing about this location = those whose offset-assigned player chose locationId
        List<Player> sortedPlayers = playerSortResult.getSortedPlayers();
        List<Player> playersWritingAboutLocation = sortedPlayers.stream()
                .filter(p -> {
                    PlayerSortResult pResult = OutcomeTypeHelper.getPlayerAssignment(gameSession, p.getAuthorId(), offsetValue);
                    return locationId.equals(pResult.getAssignedAuthor().getSelectedLocationId());
                })
                .toList();

        int playerRank = -1;
        for (int i = 0; i < playersWritingAboutLocation.size(); i++) {
            if (playersWritingAboutLocation.get(i).getAuthorId().equals(playerId)) {
                playerRank = i;
                break;
            }
        }
        if (playerRank == -1) return new ArrayList<>();

        int numPlayers = playersWritingAboutLocation.size();
        List<EncounterLabel> assignedLabels = new ArrayList<>();
        for (int i = playerRank; i < locationLabels.size(); i += numPlayers) {
            assignedLabels.add(locationLabels.get(i));
        }

        // Filter out labels already consumed by visited stories, then merge the prequel label back in
        List<EncounterLabel> availableLabels = gameSession.getStories() == null
                || gameSession.getStories().isEmpty() ? assignedLabels :
                getUnusedAssignedEncounterLabels(assignedLabels, gameSession.getStories());

        return buildLocationWrappedOutcomeTypes(assignedPlayer, availableLabels, gameSession.getAdventureMap(), prequelStory);
    }

    private List<OutcomeType> buildTraitSubTypes(StoryDistributionContext storyContext, String assignedStoryId, GameSession gameSession) {
        Story assignedStory = storyContext.sortedStories().stream()
                .filter(s -> s.getStoryId().equals(assignedStoryId))
                .findFirst()
                .orElse(null);

        if (assignedStory == null || assignedStory.getPlayerIds().isEmpty()) {
            return new ArrayList<>();
        }

        List<String> storyPlayerIds = assignedStory.getPlayerIds();
        List<Player> storyPlayers = gameSession.getPlayers().stream()
                .filter(p -> storyPlayerIds.contains(p.getAuthorId()))
                .filter(p -> p.getTraits() != null && !p.getTraits().isEmpty())
                .toList();

        if (storyPlayers.isEmpty()) {
            return new ArrayList<>();
        }

        List<Trait> relevantTraits = storyPlayers.getFirst().getTraits()
                .stream()
                .filter(trait -> trait.getTraitType() == null
                        || !trait.getTraitType().equals(TraitType.DESTINY))
                .toList();

        List<String> existingOptionIds = storyContext.assignedStories().stream().flatMap(story -> story.getSubTypes().stream()).map(OutcomeType::getId).toList();

        if (!existingOptionIds.isEmpty()) {
            relevantTraits = relevantTraits.stream().filter(trait -> !existingOptionIds.contains(trait.traitId)).toList();
        }

        if (storyPlayers.size() > 1) {
            relevantTraits = getSharedTraits(storyPlayers);
            if (relevantTraits.isEmpty()) {
                return new ArrayList<>();
            }
        }

        return relevantTraits.stream()
                .map(trait -> new OutcomeType(trait.getTraitId(),
                        (trait.getTraitType() != null ? "use " + trait.getTraitType().getName() + ": " : "use trait: ") + trait.getTraitLabel()))
                .collect(Collectors.toList());
    }

    private List<Trait> getSharedTraits(List<Player> players) {
        Set<String> commonIds = null;
        for (Player player : players) {
            Set<String> playerTraitIds = player.getTraits().stream()
                    .map(Trait::getTraitId)
                    .collect(Collectors.toSet());
            if (commonIds == null) {
                commonIds = new HashSet<>(playerTraitIds);
            } else {
                commonIds.retainAll(playerTraitIds);
            }
        }
        if (commonIds == null || commonIds.isEmpty()) {
            return new ArrayList<>();
        }
        final Set<String> finalCommonIds = commonIds;
        return players.getFirst().getTraits().stream()
                .filter(t -> finalCommonIds.contains(t.getTraitId()))
                .collect(Collectors.toList());
    }

    /**
     * Creates pre-canned options when there are no submissions for a story.
     * Randomly selects 3 options from a predefined list.
     * @param assignedStoryId The ID of the assigned story
     * @param storyPrompt The prompt text of the story
     * @return List containing a single OutcomeType with pre-canned subTypes
     */
    private List<OutcomeType> createPreCannedOptions(String assignedStoryId, String storyPrompt) {
        List<String> preCannedOptions = List.of(
            "Use your secret vegetables",
            "Ask for help",
            "Ignore them",
            "Call for the king",
            "Use your tongue",
            "Trust your instincts",
            "Set a fire",
            "Snacks!",
            "Become wet",
            "Consult with the stars",
            "Phone a friend",
            "Use your signature move: 'smooch'",
            "Run away",
            "Yell loudly!",
            "Attack",
            "Defend",
            "Examine",
            "Use your feet",
            "Try to be brave"
        );

        // Randomly select 3 options
        List<String> shuffled = new ArrayList<>(preCannedOptions);
        Collections.shuffle(shuffled);
        List<String> selectedOptions = shuffled.subList(0, Math.min(1, shuffled.size()));
        
        // Create subTypes from pre-canned options
        List<OutcomeType> preCannedSubTypes = new ArrayList<>();
        for (String optionText : selectedOptions) {
            String optionId = UUID.randomUUID().toString();
            preCannedSubTypes.add(new OutcomeType(optionId, optionText));
        }
        
        // Return single OutcomeType with story info and pre-canned subTypes
        OutcomeType storyOutcomeType = new OutcomeType(assignedStoryId, storyPrompt);
        storyOutcomeType.setSubTypes(preCannedSubTypes);
        return List.of(storyOutcomeType);
    }

    public void handleRoundZeroBoard(GameSession gameSession) {
        try {
            String gameCode = gameSession.getGameCode();
            AdventureMap adventureMap = gameSession.getAdventureMap();
            if (adventureMap == null) return;

            GameBoard gameBoard = gameSession.getGameBoard();
            if (gameBoard == null) {
                gameBoard = new GameBoard();
                gameSession.setGameBoard(gameBoard);
            }
            PlayerCoordinates playerCoords = gameBoard.getPlayerCoordinates();
            if (playerCoords == null) {
                playerCoords = new PlayerCoordinates(0, 0);
                gameBoard.setPlayerCoordinates(playerCoords);
            }
            int currentX = playerCoords.getxCoordinate();
            int y = playerCoords.getyCoordinate();

            List<Player> players = gameSession.getPlayers() == null ? new ArrayList<>() : gameSession.getPlayers()
                    .stream()
                    .filter(p -> p.getJoinedAt() != null)
                    .sorted(Comparator.comparing(Player::getSelectedLocationId, Comparator.nullsLast(Comparator.naturalOrder())))
                    .toList();

            Map<String, Integer> locationPlayerCount = new HashMap<>();
            List<TextSubmission> storyOptionSubmissions = new ArrayList<>();
            // One starting story per player, written together before the board
            List<Story> newStories = new ArrayList<>();

            for (int i = 0; i < players.size(); i++) {
                Player player = players.get(i);
                String locationId = player.getSelectedLocationId();
                if (locationId == null) continue;

                Location location = adventureMap.getLocations().stream()
                        .filter(l -> l.getId().equals(locationId))
                        .findFirst().orElse(null);
                if (location == null || location.getStartingStories() == null || location.getStartingStories().isEmpty()) continue;

                int countForLocation = locationPlayerCount.getOrDefault(locationId, 0);
                int storyIndex = Math.min(countForLocation, location.getStartingStories().size() - 1);
                locationPlayerCount.put(locationId, countForLocation + 1);

                Story template = location.getStartingStories().get(storyIndex);
                List<Option> options = template.getOptions() == null ? new ArrayList<>() : template.getOptions();

                Story story = new Story();
                story.setNewStoryId();
                story.setPrompt(template.getPrompt());
                story.setOptions(options);
                story.setGameCode(gameCode);
                Location storyLocation = new Location(location.getId(), location.getLabel(), location.getDescription(), location.getOptions(), location.getIconDirectory());
                storyLocation.setLocationId(location.getLocationId());
                storyLocation.setLocationIndex(location.getLocationIndex());
                storyLocation.setAuthorId(location.getAuthorId());
                storyLocation.setSelectedOptionId(location.getSelectedOptionId());
                storyLocation.setTraits(location.getTraits());
                storyLocation.setStartingLocation(location.isStartingLocation());
                story.setLocation(storyLocation);
                story.setAuthorId(player.getAuthorId());
                story.setPlayerId(player.getAuthorId());
                story.setPlayerIds(new ArrayList<>(List.of(player.getAuthorId())));
                story.setCreatedAt(Timestamp.now());

                EncounterLabel encounterLabel = template.getEncounterLabel() != null
                        ? template.getEncounterLabel()
                        : new EncounterLabel(location.getId(), location.getLabel());
                story.setEncounterLabel(encounterLabel);

                for (Option option : options) {
                    TextSubmission sub = new TextSubmission();
                    sub.setSubmissionId(option.getOptionId());
                    sub.setOutcomeType(option.getOptionId());
                    sub.setCurrentText(option.getOptionText());
                    sub.setOriginalText(option.getOptionText());
                    sub.setAuthorId(player.getAuthorId());
                    sub.setCreatedAt(Timestamp.now());
                    sub.setLastModified(Timestamp.now());
                    storyOptionSubmissions.add(sub);
                    if (option.getOutcomeForks() == null) continue;
                    for (OutcomeFork fork : option.getOutcomeForks()) {
                        if (fork.getRepercussions() == null || fork.getRepercussions().isEmpty()) continue;
                        List<TextAddition> additions = fork.getRepercussions().stream().map(repercussion -> {
                            TextAddition addition = new TextAddition();
                            addition.setAuthorId(player.getAuthorId());
                            addition.setAddedText(repercussion.getRepercussionSubmission());
                            addition.setSubmissionId(option.getOptionId());
                            addition.setRepercussion(repercussion);
                            return addition;
                        }).collect(Collectors.toList());
                        fork.getTextSubmission().setAdditions(additions);
                    }
                }

                story.setRoundNumber(gameSession.getRoundNumber());
                newStories.add(story);

                Encounter encounter = new Encounter(
                        encounterLabel,
                        EncounterType.NORMAL,
                        story.getStoryId(),
                        story.getPrompt()
                );
                gameBoard.setEncounter(currentX + i, y, encounter);
            }

            storyDAO.createStories(gameCode, newStories, gameSession.getRoundNumber());
            gameSessionDAO.updateDungeonGrid(gameCode, gameBoard);
            initializeMakeChoiceVotingPhase(gameSession, storyOptionSubmissions);
        } catch (Exception e) {
            System.err.println("Failed to handle round zero board: " + e.getMessage());
            e.printStackTrace();
        }
    }

    public void initializeDefiningTraits(String gameCode) {
        // Defining traits are surfaced dynamically via getOutcomeTypes(DEFINING_TRAITS_VOTING)
        // from each player's own trait list — no pre-created submissions needed.
    }

    private void handleDefiningTraitsInternal(GameSession gameSession, List<TextSubmission> winningSubmissions) {
        List<Player> updatedPlayers = new ArrayList<>();
        for (TextSubmission sub : winningSubmissions) {
            Player player = gameSession.getPlayers().stream()
                    .filter(p -> p.getAuthorId().equals(sub.getAuthorId()))
                    .findFirst().orElse(null);
            if (player == null) continue;

            OutcomeType definingOutcomeType = sub.getOutcomeTypeWithLabel();
            if (definingOutcomeType == null) continue;

            List<DefiningTrait> definingTraits = player.getDefiningTraits() != null
                    ? new ArrayList<>(player.getDefiningTraits())
                    : new ArrayList<>();

            DefiningTrait defining = new DefiningTrait(
                    definingOutcomeType.getLabel(),
                    "TRAIT",
                    "DEFINING",
                    definingOutcomeType.getClarifier()
            );
            definingTraits.add(defining);

            List<OutcomeType> subTypes = definingOutcomeType.getSubTypes();
            if (subTypes != null && !subTypes.isEmpty()) {
                OutcomeType priceOutcomeType = subTypes.getFirst();
                DefiningTrait price = new DefiningTrait(
                        priceOutcomeType.getLabel(),
                        "TRAIT",
                        "PRICE",
                        priceOutcomeType.getClarifier()
                );
                definingTraits.add(price);
            }

            player.setDefiningTraits(definingTraits);
            updatedPlayers.add(player);
        }
        gameSessionDAO.updatePlayers(gameSession.getGameCode(), updatedPlayers);
    }

    public List<TextSubmission> getMakeChoiceVotingOutcomeForks(GameSession gameSession) {
        Story currentEncounterStory = gameSession.getStoryAtCurrentPlayerCoordinates();
        if (currentEncounterStory == null || currentEncounterStory.getSelectedOptionId().isEmpty()) {
            return new ArrayList<>();
        }

        Option selectedOption = currentEncounterStory.getSelectedOption();
        if (selectedOption == null || selectedOption.getOutcomeForks() == null) {
            return new ArrayList<>();
        }
        return selectedOption.getOutcomeForks().stream().map(OutcomeFork::getTextSubmission).toList();
    }

    public List<OutcomeFork> getEpilogueOutcomeForks(GameSession gameSession) {
        Ending currentEpilogue = gameSession.getEndingAtCurrentPlayerCoordinates();
        if (currentEpilogue == null) {
            return new ArrayList<>();
        }

        return currentEpilogue.getOutcomeForks();
    }
}