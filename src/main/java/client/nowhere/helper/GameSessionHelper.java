package client.nowhere.helper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import client.nowhere.dao.*;
import client.nowhere.model.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import client.nowhere.exception.GameStateException;
import client.nowhere.exception.ResourceException;
import io.netty.util.internal.StringUtil;

import static client.nowhere.model.GameState.*;

@Component
public class GameSessionHelper {

    private final GameSessionDAO gameSessionDAO;
    private final AdventureMapDAO adventureMapDAO;
    private final StoryDAO storyDAO;
    private final EndingDAO endingDAO;
    private final UserProfileHelper userProfileHelper;
    private final FeatureFlagHelper featureFlagHelper;
    private final CollaborativeTextHelper collaborativeTextHelper;
    private final ActiveSessionDAO activeSessionDAO;
    private final GameReadHelper gameReadHelper;

    @Autowired
    public GameSessionHelper(
            GameSessionDAO gameSessionDAO,
            AdventureMapDAO adventureMapDAO,
            StoryDAO storyDAO,
            EndingDAO endingDAO,
            UserProfileHelper userProfileHelper,
            FeatureFlagHelper featureFlagHelper,
            CollaborativeTextHelper collaborativeTextHelper,
            ActiveSessionDAO activeSessionDAO,
            GameReadHelper gameReadHelper
    ) {
        this.gameSessionDAO = gameSessionDAO;
        this.adventureMapDAO = adventureMapDAO;
        this.storyDAO = storyDAO;
        this.endingDAO = endingDAO;
        this.userProfileHelper = userProfileHelper;
        this.featureFlagHelper = featureFlagHelper;
        this.collaborativeTextHelper = collaborativeTextHelper;
        this.activeSessionDAO = activeSessionDAO;
        this.gameReadHelper = gameReadHelper;
    }

    public GameSession createGameSession(String userProfileId, String adventureId, String saveGameId, Integer storiesToWritePerRound, Integer storiesToPlayPerRound, GameMode gameMode) {
        AdventureMap adventureMap = StringUtil.isNullOrEmpty(adventureId) ? null : adventureMapDAO.get(userProfileId, adventureId);
        return gameSessionDAO.createGameSession(generateSessionCode(), userProfileId, adventureMap, saveGameId, storiesToWritePerRound, storiesToPlayPerRound, gameMode);
    }

    public void deleteGame(String gameCode) {
        gameSessionDAO.deleteGame(gameCode);
    }

    public GameSession createDebugGameSession(GameSession gameSession) {
        String newGameCode = generateSessionCode();
        gameSession.setGameCode(newGameCode);

        if (gameSession.getPlayers() != null) {
            gameSession.getPlayers().forEach(player -> player.setGameCode(newGameCode));
        }
        if (gameSession.getStories() != null) {
            gameSession.getStories().forEach(story -> story.setGameCode(newGameCode));
        }
        if (gameSession.getActivePlayerSession() != null) {
            gameSession.getActivePlayerSession().setGameCode(newGameCode);
        }
        if (gameSession.getActiveGameStateSession() != null) {
            gameSession.getActiveGameStateSession().setGameCode(newGameCode);
        }

        gameSessionDAO.createGameSession(gameSession);
        if (gameSession.getStories() != null && !gameSession.getStories().isEmpty()) {
            int roundNumber = gameSession.getRoundNumber() == null ? 0 : gameSession.getRoundNumber();
            storyDAO.createStories(newGameCode, gameSession.getStories(), roundNumber);
        }
        return gameReadHelper.getFullGame(newGameCode);
    }

    public GameSession adminUpdateGameSession(GameSession gameSession) {
        GameSession newGameSession = gameReadHelper.getFullGame(gameSession.getGameCode());
        newGameSession.setGameState(gameSession.getGameState());
        return updateGameSession(newGameSession, false);
    }

    /**
     * Runs the transition out of the current state. Callers go through GameStateTransitionHelper, which
     * locks the transition first (and turns on the clients' loading indicator) so it runs once.
     */
    public GameSession updateToNextGameState(String gameCode) {
        // The phase handlers work on every story and the map
        GameSession gameSession = gameReadHelper.getFullGame(gameCode);

        if (gameSession.getGameState().equals(INIT)) {
            if (!gameSession.areAllPlayersDone()) {
                throw new GameStateException("Some players are still working on their character!");
            }
        }

        boolean locationVoting = featureFlagHelper.getFlagValue("locationVoting");
        gameSession.setGameStateToNext(locationVoting);
        return updateGameSession(gameSession, false);
    }

    public GameSession updateGameSession(GameSession gameSession, boolean isTestMode) {
        // Only the stored state and players are compared and reset here
        GameSession existingSession = gameSessionDAO.getGame(gameSession.getGameCode());

        boolean locationVoting = featureFlagHelper.getFlagValue("locationVoting");

        if(existingSession.getGameState().equals(gameSession.getGameState())) {
            return existingSession;
        }

        try {
            PhaseBaseInfo phaseBaseInfo = gameSession.getGameState().getPhaseBaseInfo("", gameSession.getRoundNumber(), gameSession.getAdventureMap().getGameSessionDisplay(), gameSession.getPlayersSortedByJoinedAt());

            List<Player> players = existingSession.getPlayers();
            ActiveGameStateSession gameStateSession =
                    gameSession.getActiveGameStateSession();
            gameStateSession.resetPlayerDoneStatus(players);
            gameSession.setActiveGameStateSession(gameStateSession);

            ActivePlayerSession activePlayerSession = new ActivePlayerSession();
            activePlayerSession.resetPlayerDoneWithTurn(players);
            activePlayerSession.resetActivePlayerSession();
            gameSession.setActivePlayerSession(activePlayerSession);

            if (gameSession.getGameState() == WHERE_ARE_WE) {
                if (gameSession.getAdventureMap() != null && !gameSession.getAdventureMap().getAdventureId().isEmpty()) {
                    gameSession.skipAdventureMapCreateMode();
                }
            }

            if (gameSession.getGameState().equals(phaseBaseInfo.winningState()) && !gameSession.getGameState().equals(NAVIGATE_WINNER)) {
                collaborativeTextHelper.calculateWinningSubmission(gameSession);
                if (!gameSession.getGameState().equals(MAKE_OUTCOME_CHOICE_WINNER)
                        && !gameSession.getGameState().equals(LOCATION_OPTION_MAKE_CHOICE_WINNER)
                        && !gameSession.getGameState().equals(MAKE_PARTNER_CHOICE_WINNER)
                        && !gameSession.getGameState().equals(ACCEPT_PARTNER_CHOICE_WINNER)
                ) {
                    gameSession.setGameStateToNext(locationVoting);
                }
            }

            switch (gameSession.getGameState()) {
                case GENERATE_LOCATION_AUTHORS:
                    generateLocationAuthors(gameSession, players);
                    gameSession.setGameStateToNext();
                    break;
                case GENERATE_OCCUPATION_AUTHORS:
                    players.forEach(player -> player.setBasePlayerStats(
                            gameSession.getAdventureMap().getStatTypes(), 4
                    ));
                    gameSessionDAO.updatePlayers(gameSession.getGameCode(), players);
                    gameSession.setPlayers(players);
                    assignLocationOptionAuthors(gameSession, players);
                    gameSession.setGameStateToNext();
                    break;
                case PREAMBLE:
                    if (
                        gameSession.getAdventureMap() != null &&
                        gameSession.getUserProfileId() != null && 
                        !gameSession.getUserProfileId().isEmpty()
                    ) {
                        String saveGameId = userProfileHelper.saveGameSessionAdventureMapToUserProfile(gameSession);

                        if (!saveGameId.isEmpty()) {
                            gameSession.setSaveGameId(saveGameId);
                        }
                    }
                    break;
                case GENERATE_WRITE_PROMPT_AUTHORS:
                case GENERATE_WRITE_PROMPT_AUTHORS_AGAIN:
                    assignStoryAuthors(gameSession, isTestMode, players);
                    gameSession.setGameStateToNext();
                    break;
                case GENERATE_WRITE_OPTION_AUTHORS:
                case GENERATE_WRITE_OPTION_AUTHORS_AGAIN:
                    assignStoryOptionAuthors(gameSession, players);
                    gameSession.setGameStateToNext();
                    break;
                case ROUND1:
                case ROUND2:
                case RITUAL:
                case ENDING:
                    activePlayerSession.setFirstPlayerTurn(players);
                    break;
                case GENERATE_ENDINGS:
                    List<Ending> authorEndings = new ArrayList<>();

                    int totalPlayerFavor = players.stream()
                            .mapToInt(Player::getFavor)
                            .sum();

                    int totalRitualFavor = gameSession.getTotalPointsTowardsVictory();
                    gameSession.setTotalPointsTowardsVictory(totalRitualFavor + totalPlayerFavor);

                    boolean didWeSucceed = gameSession.getTotalPointsTowardsVictory() > (12 * players.size());
                    gameSession.setDidWeSucceed(didWeSucceed);

                    //Per turn per player possible total:
                    // 1 per turn for location = 4
                    // player stat start = 4
                    // 2 per turn max for stories = 8
                    // 2 x Each Success for Ending Ritual (4) = 8
                    // Max = 24, Min = 0
                    // Average = 2 for location + 4 player stat + 8 for ritual = 14 each player

                    //Per turn per player possible total (with single turn and negative values):
                    // 1 per turn for location = 2
                    // player stat start = 4
                    // 1 per turn max for stories = 4
                    // 1-10 for rituals (one high and one low) = average = 5
                    //Average =

                    for (int authorIndex = 0; authorIndex < players.size(); authorIndex++) {
                        int playerIndex = authorIndex + 1 >= players.size() ? 0 : authorIndex + 1;
                        String authorId = players.get(authorIndex).getAuthorId();
                        String playerId = players.get(playerIndex).getAuthorId();

                        Ending authorEnding = new Ending(authorId, playerId);
                        authorEnding.setPlayerUsername(players.get(playerIndex).getUserName());
                        List<Story> storiesPlayedByPlayer
                                = storyDAO.getPlayedStories(gameSession.getGameCode(), false, playerId);

                        //Filter this out so it only contains the option that the player picked
                        storiesPlayedByPlayer.forEach(story ->
                                story.setOptions(
                                        story.getOptions().stream()
                                                .filter(option -> option.getOptionId().equals(story.getSelectedOptionId()))
                                                .collect(Collectors.toList())
                                )
                        );

                        authorEnding.setAssociatedStories(storiesPlayedByPlayer);
                        // Option ritual = ritualDAO.getRitualJob(gameSession.getGameCode(), playerId);
                        // authorEnding.setAssociatedRitualOption(ritual);
                        authorEnding.setDidWeSucceed(gameSession.getDidWeSucceed());
                        authorEndings.add(authorEnding);

                        endingDAO.createEnding(gameSession.getGameCode(), authorEnding);
                    }
                    gameSession.setGameStateToNext();
                    break;
                case MAKE_OUTCOME_CHOICE_VOTING:
                    if(collaborativeTextHelper.getMakeChoiceVotingOutcomeForks(gameSession).size() < 2) {
                        gameSession.setGameStateToNext(locationVoting);
                    }
                    break;
                case MAKE_EPILOGUE_CHOICE_VOTING:
                    if (collaborativeTextHelper.getEpilogueOutcomeForks(gameSession).size() < 2) {
                        gameSession.setGameStateToNext(locationVoting);
                    }
                case MAKE_PARTNER_CHOICE_VOTING:
                    if (shouldSkipPartnerChoicePhases(gameSession, gameSession.getStoryAtCurrentPlayerCoordinates())) {
                        gameSession.setGameState(MAKE_CHOICE_VOTING);
                    } else {
                        collaborativeTextHelper.initializeMakePartnerChoiceVoting(gameSession.getGameCode());
                    }
                    break;
                case MAKE_PARTNER_CHOICE_WINNER:
                    CollaborativeTextPhase makePartnerPhase = collaborativeTextHelper.loadPhase(gameSession, MAKE_PARTNER_CHOICE_VOTING);
                    if (makePartnerPhase.getPlayerVotes().isEmpty()) {
                        gameSession.setGameState(MAKE_CHOICE_VOTING);
                    } else {
                        collaborativeTextHelper.initializeAcceptPartnerChoiceVoting(gameSession, makePartnerPhase);
                        gameSession.setGameState(ACCEPT_PARTNER_CHOICE_VOTING);
                    }
                    break;
                case LOCATION_VOTING:
                    collaborativeTextHelper.initializeLocationVoting(gameSession.getGameCode());
                    break;
                case SET_ENCOUNTERS:
                    if (gameSession.getRoundNumber() == 0) {
                        collaborativeTextHelper.handleRoundZeroBoard(gameSession);
                        ActivePlayerSession playerSession = gameSession.getActivePlayerSession();
                        playerSession.setGameCode(gameSession.getGameCode());
                        // handleRoundZeroBoard just wrote the board and its stories
                        GameSession refreshedSession = gameSessionDAO.getGame(gameSession.getGameCode());
                        Location playerLocation = gameReadHelper.getCurrentEncounterStory(refreshedSession).getLocation();
                        collaborativeTextHelper.setLocationTraitOutcomeDisplay(gameSession.getPlayers(), playerLocation, playerSession);
                        gameSession.setGameState(NAVIGATE_WINNER);
                    } else if (locationVoting && gameSession.getRoundNumber() >= 2) {
                        gameSession.setGameState(WHAT_HAPPENS_HERE);
                    }
                    break;
                case DEFINING_TRAITS_VOTING:
                    collaborativeTextHelper.initializeDefiningTraits(gameSession.getGameCode());
                    break;
                case NAVIGATE_WINNER:
                    Story lastEncounterStory = gameSession.getStoryAtCurrentPlayerCoordinates();
                    if (lastEncounterStory != null && lastEncounterStory.getSelectedOption() != null) {
                        Encounter nextEncounter = collaborativeTextHelper.navigateToNextCoordinate(gameSession);
                        Story nextEncounterStory = gameSession.getStories().stream()
                                                .filter(story -> story.getStoryId().equals(nextEncounter.getStoryId()))
                                                .toList().stream().findFirst().orElse(null);

                        if (nextEncounterStory != null) {
                            String lastLocationId = lastEncounterStory.getLocation().getId();
                            if (nextEncounterStory.getLocation().getId().equals(lastLocationId)) {
                                if (shouldSkipPartnerChoicePhases(gameSession, nextEncounterStory)) {
                                    gameSession.setGameState(MAKE_CHOICE_VOTING);
                                } else {
                                    gameSession.setGameStateToNext(locationVoting);
                                }
                            } else {
                                ActivePlayerSession navigateWinnerSession = gameSession.getActivePlayerSession();
                                navigateWinnerSession.setGameCode(gameSession.getGameCode());
                                collaborativeTextHelper.setLocationTraitOutcomeDisplay(gameSession.getPlayers(), nextEncounterStory.getLocation(), navigateWinnerSession);
                            }
                        } else {
                            if (gameSession.getRoundNumber() < 2) {
                                if (locationVoting) {
                                    gameSession.setGameState(PREAMBLE_AGAIN);
                                } else {
                                    gameSession.setGameState(WHAT_HAPPENS_HERE);
                                }
                                gameSession.setRoundNumber(gameSession.getRoundNumber() + 1);
                            } else {
                                gameSession.setGameState(ENDING_PREAMBLE);
                            }
                        }
                    } else {
                        if (lastEncounterStory != null) {
                            ActivePlayerSession navigateWinnerSession = gameSession.getActivePlayerSession();
                            navigateWinnerSession.setGameCode(gameSession.getGameCode());
                            collaborativeTextHelper.setLocationTraitOutcomeDisplay(gameSession.getPlayers(), lastEncounterStory.getLocation(), navigateWinnerSession);
                        }
                    }
                    break;
                case NAVIGATE_EPILOGUES_WINNER:
                    Ending currentEnding = gameSession.getEndingAtCurrentPlayerCoordinates();
                    if (currentEnding != null) {
                        Encounter nextEncounter = collaborativeTextHelper.navigateToNextCoordinate(gameSession);
                        Ending nextEncounterEnding = gameSession.getEndings().stream()
                                .filter(ending -> ending.getPlayerId().equals(nextEncounter.getStoryId()))
                                .toList().stream().findFirst().orElse(null);

                        if (nextEncounterEnding != null) {
                            gameSession.setGameStateToNext(locationVoting);
                        } else {
                            gameSession.setGameState(FINALE);
                        }
                    }
                default:
                    break;
            }
        } catch (Exception e) {
            System.out.println("Game State transition stopped");
            throw new ResourceException("Game State update failure", e);
        }

        return gameSessionDAO.updateGameSession(gameSession);
    }

    private void generateLocationAuthors(GameSession gameSession, List<Player> players) {
        List<StatType> statTypes = gameSession.getAdventureMap().getStatTypes();
        if (statTypes == null || statTypes.isEmpty()) {
            System.out.println("No StatTypes available for location generation");
            return;
        }

        List<Location> newLocations = new ArrayList<>();
        
        for (int i = 0; i < players.size(); i++) {
            Player player = players.get(i);
            Location location = new Location();
            location.setAuthorId(player.getAuthorId());
            
            List<Option> options = new ArrayList<>();
            
            StatType primaryStatType = statTypes.get(i % statTypes.size());
            StatType secondaryStatType1 = statTypes.get((i + 1) % statTypes.size());
            StatType secondaryStatType2 = statTypes.get((i + 2) % statTypes.size());
            
            Option option1 = createLocationOption(primaryStatType, secondaryStatType1);
            Option option2 = createLocationOption(primaryStatType, secondaryStatType2);
                         
            options.add(option1);
            options.add(option2);
            location.setOptions(options);
            
            newLocations.add(location);
        }
        
        for (Location location : newLocations) {
            gameSession.getAdventureMap().getLocations().add(location);
            adventureMapDAO.addLocation(gameSession.getGameCode(), location);
        }
    }

    private void assignLocationOptionAuthors(GameSession gameSession, List<Player> players) {
        Map<String, Integer> outcomeAuthorCount = players.stream()
                .collect(Collectors.toMap(Player::getAuthorId, p -> 0));

        List<Location> locations = adventureMapDAO.getLocations(gameSession.getGameCode());
        List<Location> locationsWithOptions = locations.stream()
                .filter(location -> location.getOptions() != null && !location.getOptions().isEmpty())
                .toList();
        
        // Randomize order for fair distribution
        List<Location> shuffledLocations = new ArrayList<>(locationsWithOptions);
        Collections.shuffle(shuffledLocations, new Random(shuffledLocations.size()));
        
        for (Location location : shuffledLocations) {
            // Get options that need authors
            List<Option> options = location.getOptions().stream()
                    .filter(option -> option.getOutcomeAuthorId().isEmpty())
                    .toList();
            
            if (options.isEmpty()) {
                continue;
            }

            // Find eligible authors (not the location author)
            Optional<Player> selectedAuthor = findAuthorWithFewestAssignments(
                    players, 
                    List.of(location.getAuthorId()), 
                    outcomeAuthorCount
            );

            if (selectedAuthor.isPresent()) {
                String authorId = selectedAuthor.get().getAuthorId();
                options.forEach(option -> option.setOutcomeAuthorId(authorId));
                outcomeAuthorCount.put(authorId, outcomeAuthorCount.get(authorId) + options.size());
            }
            
            adventureMapDAO.updateLocation(gameSession.getGameCode(), location);
        }
    }

    private void assignStoryOptionAuthors(GameSession gameSession, List<Player> players) {
        Map<String, Integer> outcomeAuthorCount = players.stream()
                .collect(Collectors.toMap(Player::getAuthorId, p -> 0));

        // Get stories that need outcome authors
        Set<Story> remainingStories = gameSession.getStories().stream()
                .filter(story -> !story.getPlayerId().isEmpty() && story.getSelectedOptionId().isEmpty())
                .filter(story -> story.getOptions().stream().anyMatch(option -> option.getOutcomeAuthorId().isEmpty()))
                .collect(Collectors.toSet());
        
        // Stories given an outcome author, written together once every story is assigned
        List<Story> assignedStories = new ArrayList<>();

        // Process stories ensuring fair distribution
        while (!remainingStories.isEmpty()) {
            boolean anyStoryAssigned = false;
            
            // Randomize order each iteration for fair distribution
            List<Story> shuffledStories = new ArrayList<>(remainingStories);
            Collections.shuffle(shuffledStories, new Random());
            
            for (Story story : shuffledStories) {
                // Get options that need authors
                List<Option> options = story.getOptions().stream()
                        .filter(option -> option.getOutcomeAuthorId().isEmpty())
                        .toList();
                
                if (options.isEmpty()) {
                    remainingStories.remove(story);
                    continue;
                }

                // Build eligible authors dynamically based on current state
                // Eligible authors are those who:
                // 1. Are not the story's player
                // 2. Are not the story's author
                // 3. Have stories remaining that they could be assigned to (to ensure everyone gets a chance)
                List<Player> eligibleAuthors = players.stream()
                        .filter(p -> !p.getAuthorId().equals(story.getPlayerId()))
                        .filter(p -> !p.getAuthorId().equals(story.getAuthorId()))
                        .filter(p -> remainingStories.stream().anyMatch(s -> 
                            !s.getPlayerId().equals(p.getAuthorId()) && 
                            !s.getAuthorId().equals(p.getAuthorId())
                        ))
                        .sorted(Comparator
                                .comparingInt((Player p) -> outcomeAuthorCount.get(p.getAuthorId())) // FEWEST assignments first
                                .thenComparingInt(p -> (int) remainingStories.stream()
                                        .filter(s -> !s.getPlayerId().equals(p.getAuthorId()) && 
                                                    !s.getAuthorId().equals(p.getAuthorId()))
                                        .count()) // THEN fewest eligible stories remaining
                        )
                        .collect(Collectors.toList());

                if (eligibleAuthors.isEmpty()) {
                    // If no eligible authors with remaining stories, just pick any eligible author
                    eligibleAuthors = players.stream()
                            .filter(p -> !p.getAuthorId().equals(story.getPlayerId()))
                            .filter(p -> !p.getAuthorId().equals(story.getAuthorId()))
                            .sorted(Comparator.comparingInt((Player p) -> outcomeAuthorCount.get(p.getAuthorId())))
                            .toList();
                }

                if (!eligibleAuthors.isEmpty()) {
                    Player selectedAuthor = eligibleAuthors.getFirst();
                    String authorId = selectedAuthor.getAuthorId();
                    
                    // Assign all options for this story to the selected author
                    options.forEach(option -> option.setOutcomeAuthorId(authorId));
                    outcomeAuthorCount.put(authorId, outcomeAuthorCount.get(authorId) + options.size());
                    
                    assignedStories.add(story);
                    remainingStories.remove(story);
                    anyStoryAssigned = true;
                }
            }
            
            // If no stories were assigned in this iteration, break to avoid infinite loop
            if (!anyStoryAssigned) {
                break;
            }
        }
        storyDAO.updateStories(assignedStories);
    }
    
    private Optional<Player> findAuthorWithFewestAssignments(
            List<Player> players, 
            List<String> excludedAuthorIds, 
            Map<String, Integer> outcomeAuthorCount
    ) {
        List<Player> eligiblePlayers = players.stream()
                .filter(p -> !excludedAuthorIds.contains(p.getAuthorId()))
                .collect(Collectors.toList());
        
        if (eligiblePlayers.isEmpty()) {
            return Optional.empty();
        }
        
        // Find the minimum count
        int minCount = eligiblePlayers.stream()
                .mapToInt(p -> outcomeAuthorCount.get(p.getAuthorId()))
                .min()
                .orElse(0);
        
        // Get all players with the minimum count
        List<Player> playersWithMinCount = eligiblePlayers.stream()
                .filter(p -> outcomeAuthorCount.get(p.getAuthorId()) == minCount)
                .collect(Collectors.toList());
        
        // Randomly select one from players with minimum count for fair distribution
        if (playersWithMinCount.size() == 1) {
            return Optional.of(playersWithMinCount.get(0));
        } else {
            Collections.shuffle(playersWithMinCount, new Random());
            return Optional.of(playersWithMinCount.get(0));
        }
    }
    
    private void assignStoryAuthors(
            GameSession gameSession,
            boolean isTestMode,
            List<Player> players
    ) {
        Set<Story> remainingUnwrittenStories = gameSession.getStories().stream()
                .filter(story -> story.getAuthorId().isEmpty()).collect(Collectors.toSet());

        Map<String, Integer> authorStoryCount = new HashMap<>();
        Map<String, Integer> authorOutcomeCount = new HashMap<>();
        for (Player player : players) {
            authorStoryCount.put(player.getAuthorId(), 0);
            authorOutcomeCount.put(player.getAuthorId(), 0);
        }

        // Stories given an author, written together once every story is assigned
        List<Story> assignedStories = new ArrayList<>();
        while (!remainingUnwrittenStories.isEmpty()) {
            for (Story unwrittenStory : new ArrayList<>(remainingUnwrittenStories)) {
                String playerId = unwrittenStory.getPlayerId();

                // Build eligible authors dynamically based on current state
                List<Player> eligibleAuthors = players.stream()
                        .filter(p -> !p.getAuthorId().equals(playerId))
                        .filter(p -> remainingUnwrittenStories.stream().anyMatch(
                                s -> !s.getPlayerId().equals(p.getAuthorId())
                        ))
                        .sorted(Comparator
                                .comparingInt((Player p) -> authorStoryCount.get(p.getAuthorId())) // FEWEST authored stories first
                                .thenComparingInt(p -> (int) remainingUnwrittenStories.stream()
                                        .filter(s -> !s.getPlayerId().equals(p.getAuthorId()))
                                        .count()) // THEN fewest eligible stories
                        )
                        .collect(Collectors.toList());

                if (eligibleAuthors.isEmpty()) {
                    continue;
                }

                Player selectedAuthor = eligibleAuthors.getFirst();
                unwrittenStory.setAuthorId(selectedAuthor.getAuthorId());

                if (isTestMode) {
                    unwrittenStory.setPrompt(UUID.randomUUID().toString());
                    unwrittenStory.getOptions().get(0).setAttemptText(UUID.randomUUID().toString());
                    unwrittenStory.getOptions().get(0).setOptionText(UUID.randomUUID().toString());

                    unwrittenStory.getOptions().get(1).setAttemptText(UUID.randomUUID().toString());
                    unwrittenStory.getOptions().get(1).setOptionText(UUID.randomUUID().toString());
                }

                assignedStories.add(unwrittenStory);
                authorStoryCount.put(selectedAuthor.getAuthorId(), authorStoryCount.get(selectedAuthor.getAuthorId()) + 1);
                remainingUnwrittenStories.remove(unwrittenStory);
            }
        }
        storyDAO.updateStories(assignedStories);
    }

    /**
     * Creates a location option with primary and secondary StatTypes
     */
    private Option createLocationOption(StatType primaryStatType, StatType secondaryStatType) {
        Option option = new Option();
        option.setSuccessResults(createSuccessResults(primaryStatType, secondaryStatType));
        return option;
    }

    /**
     * Creates success results with primary and secondary StatTypes
     */
    private ArrayList<OutcomeStat> createSuccessResults(StatType primaryStatType, StatType secondaryStatType) {
        ArrayList<OutcomeStat> successResults = new ArrayList<>();
        
        // Add primary StatType
        OutcomeStat primaryOutcome = new OutcomeStat();
        primaryOutcome.setPlayerStat(new PlayerStat(primaryStatType, 1));
        successResults.add(primaryOutcome);
        
        // Add secondary StatType
        OutcomeStat secondaryOutcome = new OutcomeStat();
        secondaryOutcome.setPlayerStat(new PlayerStat(secondaryStatType, 1));
        successResults.add(secondaryOutcome);
        
        return successResults;
    }

    private String generateSessionCode() {
        String CHARS = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
        StringBuilder stringBuilder = new StringBuilder();
        Random rnd = new Random();
        while (stringBuilder.length() < 6) {
            int index = (int) (rnd.nextFloat() * CHARS.length());
            stringBuilder.append(CHARS.charAt(index));
        }
        return stringBuilder.toString();
    }

    public Player joinPlayer(Player player) {
        player.setGameCode(player.getGameCode().toUpperCase(Locale.ROOT));

        GameSession gameSession =
                this.gameReadHelper.getGameWithMap(player.getGameCode());

        List<Player> alreadyJoinedPlayers = gameSession.getPlayers();

        Optional<Player> alreadyJoined = alreadyJoinedPlayers.stream().filter(alreadyJoinedPlayer ->
                alreadyJoinedPlayer.getUserName().equals(player.getUserName())).collect(Collectors.toList()).stream().findAny();

        if(alreadyJoined.isPresent()) {
            return alreadyJoined.get();
        } else if (gameSession.isAfterGameState(GameState.WRITE_PROMPTS)) {
            throw new GameStateException("New players cannot join after locations have been selected.");
        }

        if(alreadyJoinedPlayers.isEmpty()) {
            player.setFirstPlayer(true);
        }

        if (gameSession.getAdventureMap() != null) {
            player.setBasePlayerStats(gameSession.getAdventureMap().getStatTypes(), 4);
        }

        player.createRandomAuthorId();
        player.setJoinedAt(new Date());
        return this.gameSessionDAO.joinGameSession(player);
    }

    public List<Player> getPlayers(String gameCode) {
        return this.gameSessionDAO.getPlayers(gameCode);
    }

    /** GET /game: the game with every story and its map, as clients expect */
    public GameSession getGame(String gameCode) {
        return this.gameReadHelper.getFullGame(gameCode);
    }

    public Player updatePlayer(Player player) {
        return this.gameSessionDAO.updatePlayer(player);
    }

    public Player getPlayer(String gameCode, String authorId) {
        return this.gameSessionDAO.getPlayer(gameCode, authorId);
    }

    static List<Player> getAvailablePartnersAtLocation(GameSession gameSession, String locationId, String currentStoryPlayerId) {
        List<Player> playersAtLocation = gameSession.getPlayers().stream()
                .filter(p -> !currentStoryPlayerId.equals(p.getAuthorId())
                        && locationId.equals(p.getSelectedLocationId()))
                .toList();

        Set<String> playerIdsAtLocation = playersAtLocation.stream()
                .map(Player::getAuthorId)
                .collect(Collectors.toSet());

        Set<String> existingPartnerIds = gameSession.getStories().stream()
                .filter(story -> playerIdsAtLocation.contains(story.getPlayerId()))
                .flatMap(story -> story.getPartnerIds().stream())
                .collect(Collectors.toSet());

        return playersAtLocation.stream()
                .filter(p -> !existingPartnerIds.contains(p.getAuthorId()))
                .toList();
    }

    private boolean shouldSkipPartnerChoicePhases(GameSession gameSession, Story nextEncounterStory) {
        return true;

//        if(gameSession.getRoundNumber() == 0) return true;
//        if (nextEncounterStory == null) return true;
//        if (!nextEncounterStory.getPartnerIds().isEmpty()) return true;
//
//        String storyPlayerId = nextEncounterStory.getPlayerId();
//        Player storyPlayer = gameSession.getPlayers().stream()
//                .filter(p -> p.getAuthorId().equals(storyPlayerId))
//                .findFirst().orElse(null);
//        if (storyPlayer == null || storyPlayer.getSelectedLocationId() == null) return true;
//
//        return getAvailablePartnersAtLocation(
//                gameSession, storyPlayer.getSelectedLocationId(), storyPlayerId).isEmpty();
    }
}
