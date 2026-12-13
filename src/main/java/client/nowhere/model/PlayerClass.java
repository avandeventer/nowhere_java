package client.nowhere.model;

import java.util.List;

public enum PlayerClass {
    Bard(
            "Bard",
            "Your skill with spreading a good tale allows you to spread story outcomes to all other players at the same location.",
            List.of (RepercussionType.ALL_PLAYERS)
    ),
    Herald(
            "Herald",
            "Your rank allows you to give new Titles to other players, changing their names",
            List.of(RepercussionType.TITLE)
    ),
    Scribe(
            "Scribe",
            "Your fondness for recording the histories of other adventurers allows you to add Traits to other players",
            List.of(RepercussionType.TRAIT)
    ),
    Fabulist(
            "Fabulist",
            "Your penchant for writing fables allows you to add Companions to other players",
            List.of(RepercussionType.COMPANION)
    );

    public final String name;
    public final String description;
    public final List<RepercussionType> repercussionTypes;

    PlayerClass(String name, String description, List<RepercussionType> repercussionTypes) {
        this.name = name;
        this.description = description;
        this.repercussionTypes = repercussionTypes;
    }
}
