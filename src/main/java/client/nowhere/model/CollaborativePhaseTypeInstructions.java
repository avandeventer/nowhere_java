package client.nowhere.model;

public record CollaborativePhaseTypeInstructions(
    String phaseModeInstructions,
    String contributionPhaseInstructions,
    int wordLimit
) {
    public static CollaborativePhaseTypeInstructions empty() {
        return new CollaborativePhaseTypeInstructions("", "", 30);
    }
}
