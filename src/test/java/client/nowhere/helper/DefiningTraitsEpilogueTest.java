package client.nowhere.helper;

import client.nowhere.dao.*;
import client.nowhere.model.*;
import client.nowhere.util.GameReads;
import client.nowhere.util.InMemoryCollaborativeTextDAO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * DEFINING_TRAITS_VOTING (each player votes one of their own traits as DEFINING or PRICE) and the
 * WRITE_EPILOGUES follow-up (the epilogue author picks the complementary trait for the player they
 * write about).
 */
public class DefiningTraitsEpilogueTest {

    @Mock private GameSessionDAO gameSessionDAO;
    @Mock private AdventureMapDAO adventureMapDAO;
    @Mock private AdventureMapHelper adventureMapHelper;
    @Mock private StoryDAO storyDAO;
    @Mock private FeatureFlagHelper featureFlagHelper;
    @Mock private ActiveSessionDAO activeSessionDAO;
    @Mock private EndingDAO endingDAO;

    private InMemoryCollaborativeTextDAO collaborativeTextDAO;
    private CollaborativeTextHelper collaborativeTextHelper;

    private static final String BRAVE = "trait-brave";
    private static final String CURSED = "trait-cursed";
    private static final String HERO = "trait-hero-destiny";
    private static final String SHARED_LOCATION_TRAIT = "trait-forest";

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        collaborativeTextDAO = new InMemoryCollaborativeTextDAO();
        collaborativeTextHelper = new CollaborativeTextHelper(
                gameSessionDAO, collaborativeTextDAO, adventureMapDAO,
                adventureMapHelper, storyDAO, featureFlagHelper, new OutcomeTypeHelper(), activeSessionDAO,
                endingDAO, GameReads.gameReadHelper(gameSessionDAO, storyDAO, adventureMapDAO));
    }

    private static Player player(String id, String name, int joinOrder, List<Trait> traits) {
        Player player = new Player();
        player.setAuthorId(id);
        player.setUserName(name);
        player.setJoinedAt(new java.util.Date(1_000_000L + joinOrder));
        player.setTraits(new ArrayList<>(traits));
        return player;
    }

    private static GameSession game(GameState state, List<Player> players) {
        GameSession gameSession = new GameSession();
        gameSession.setGameCode("TEST1");
        gameSession.setGameState(state);
        gameSession.setRoundNumber(2);
        gameSession.setPlayers(players);
        gameSession.setStories(new ArrayList<>());
        return gameSession;
    }

    @Test
    void initializeDefiningTraits_writesDefiningAndPriceOptionPerOwnNonDestinyTrait() {
        Player andy = player("andy", "Andy", 0, List.of(
                new Trait(BRAVE, "Brave", TraitType.STANDARD),
                new Trait(SHARED_LOCATION_TRAIT, "Forest-born", TraitType.STANDARD),
                new Trait(HERO, "Hero", TraitType.DESTINY)));
        Player joe = player("joe", "Joe", 1, List.of(
                new Trait(SHARED_LOCATION_TRAIT, "Forest-born", TraitType.STANDARD)));
        GameSession gameSession = game(GameState.DEFINING_TRAITS_VOTING, List.of(andy, joe));

        collaborativeTextHelper.initializeDefiningTraits(gameSession);

        List<TextSubmission> submissions = collaborativeTextDAO.phase(gameSession, GameState.DEFINING_TRAITS_VOTING).getSubmissions();
        // Andy: 2 non-destiny traits x 2 types; Joe: 1 trait x 2 types
        assertEquals(6, submissions.size());
        assertEquals(6, submissions.stream().map(TextSubmission::getSubmissionId).distinct().count(),
                "ids are player-scoped, so a shared location trait doesn't collide");
        assertTrue(submissions.stream().noneMatch(s -> HERO.equals(s.getOutcomeTypeWithLabel().getId())));

        Map<String, List<TextSubmission>> andyBraveOptions = submissions.stream()
                .filter(s -> "andy".equals(s.getAuthorId()) && BRAVE.equals(s.getOutcomeTypeWithLabel().getId()))
                .collect(Collectors.groupingBy(TextSubmission::getOutcomeType));
        assertEquals(1, andyBraveOptions.get("DEFINING").size());
        assertEquals(1, andyBraveOptions.get("PRICE").size());
        assertEquals("Brave", andyBraveOptions.get("DEFINING").getFirst().getOutcomeTypeWithLabel().getLabel());
        assertEquals("Brave", andyBraveOptions.get("PRICE").getFirst().getOutcomeTypeWithLabel().getLabel());
    }

    @Test
    void definingTraitsVote_givesEachVoterOneDefiningTraitOfTheChosenType() {
        Player andy = player("andy", "Andy", 0, List.of(
                new Trait(BRAVE, "Brave", TraitType.STANDARD),
                new Trait(CURSED, "Cursed", TraitType.STANDARD)));
        Player joe = player("joe", "Joe", 1, List.of(new Trait(BRAVE, "Brave", TraitType.STANDARD)));
        GameSession gameSession = game(GameState.DEFINING_TRAITS_VOTING, List.of(andy, joe));
        collaborativeTextHelper.initializeDefiningTraits(gameSession);

        String voteScope = PhasePaths.voteScope(gameSession);
        String phasePath = PhasePaths.phasePath(gameSession, GameState.DEFINING_TRAITS_VOTING);
        collaborativeTextDAO.putVotes(phasePath, voteScope, "andy",
                List.of(new PlayerVote("", "andy", "andy_" + CURSED + "_PRICE", 1)));
        // Joe tries to vote on Andy's option: ignored, so Joe gets nothing
        collaborativeTextDAO.putVotes(phasePath, voteScope, "joe",
                List.of(new PlayerVote("", "joe", "andy_" + BRAVE + "_DEFINING", 1)));

        GameReads.stub(gameSessionDAO, storyDAO, adventureMapDAO, code -> gameSession);
        List<TextSubmission> winners = collaborativeTextHelper.calculateWinningSubmission(gameSession);

        assertEquals(1, winners.size());
        assertEquals(1, andy.getDefiningTraits().size());
        DefiningTrait chosen = andy.getDefiningTraits().getFirst();
        assertEquals("Cursed", chosen.getTraitName());
        assertEquals("PRICE", chosen.getType());
        assertNull(joe.getDefiningTraits());
    }

    @Test
    void epilogueOutcomeType_offersRemainingTraitsAsTheComplementaryType() {
        Player andy = player("andy", "Andy", 0, List.of(
                new Trait(BRAVE, "Brave", TraitType.STANDARD),
                new Trait(CURSED, "Cursed", TraitType.STANDARD),
                new Trait(HERO, "Hero", TraitType.DESTINY)));
        andy.setDefiningTraits(new ArrayList<>(List.of(new DefiningTrait("Cursed", "TRAIT", "PRICE", ""))));

        OutcomeType epilogue = CollaborativeTextHelper.buildEpilogueOutcomeType(andy, List.of());

        assertEquals("andy", epilogue.getId());
        List<String> headerLabels = epilogue.getHeaders().stream().map(Header::getLabel).toList();
        assertTrue(headerLabels.contains("Price: Cursed"), "chosen trait header; was " + headerLabels);
        assertTrue(headerLabels.contains("Hero"), "destiny badge header; was " + headerLabels);
        assertEquals(List.of("Defining: Brave"), epilogue.getSubTypes().stream().map(OutcomeType::getLabel).toList());
        assertEquals(BRAVE, epilogue.getSubTypes().getFirst().getId());
    }

    @Test
    void epilogueOutcomeType_withoutAChosenTraitOffersEveryTraitAsDefining() {
        Player andy = player("andy", "Andy", 0, List.of(
                new Trait(BRAVE, "Brave", TraitType.STANDARD),
                new Trait(CURSED, "Cursed", TraitType.STANDARD)));

        OutcomeType epilogue = CollaborativeTextHelper.buildEpilogueOutcomeType(andy, List.of());

        assertEquals(List.of("Defining: Brave", "Defining: Cursed"),
                epilogue.getSubTypes().stream().map(OutcomeType::getLabel).toList());
    }

    @Test
    void addComplementaryDefiningTrait_appendsOnceWithTheOtherType() {
        Player andy = player("andy", "Andy", 0, List.of(
                new Trait(BRAVE, "Brave", TraitType.STANDARD),
                new Trait(CURSED, "Cursed", TraitType.STANDARD)));
        andy.setDefiningTraits(new ArrayList<>(List.of(new DefiningTrait("Cursed", "TRAIT", "PRICE", ""))));
        OutcomeType picked = new OutcomeType(BRAVE, "Defining: Brave");

        CollaborativeTextHelper.addComplementaryDefiningTrait(andy, picked);
        CollaborativeTextHelper.addComplementaryDefiningTrait(andy, picked);

        assertEquals(2, andy.getDefiningTraits().size());
        DefiningTrait added = andy.getDefiningTraits().get(1);
        assertEquals("Brave", added.getTraitName());
        assertEquals("DEFINING", added.getType());
    }
}
