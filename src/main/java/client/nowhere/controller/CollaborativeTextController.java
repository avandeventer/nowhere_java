package client.nowhere.controller;

import client.nowhere.helper.CollaborativeTextHelper;
import client.nowhere.helper.CollaborativeTextPhaseInfoHelper;
import client.nowhere.helper.VotingHelper;
import client.nowhere.model.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@CrossOrigin(maxAge = 3600)
@RestController
public class CollaborativeTextController {

    private final CollaborativeTextHelper collaborativeTextHelper;
    private final VotingHelper votingHelper;
    private final CollaborativeTextPhaseInfoHelper collaborativeTextPhaseInfoHelper;

    @Autowired
    public CollaborativeTextController(CollaborativeTextHelper collaborativeTextHelper, VotingHelper votingHelper, CollaborativeTextPhaseInfoHelper collaborativeTextPhaseInfoHelper) {
        this.collaborativeTextHelper = collaborativeTextHelper;
        this.votingHelper = votingHelper;
        this.collaborativeTextPhaseInfoHelper = collaborativeTextPhaseInfoHelper;
    }

    @PostMapping("/collaborativeText")
    @ResponseBody
    public CollaborativeTextPhase submitTextAddition(@RequestBody TextAddition textAddition, @RequestParam String gameCode) {
        return this.collaborativeTextHelper.submitTextAddition(gameCode, textAddition);
    }

    @GetMapping("/collaborativeText")
    @ResponseBody
    public CollaborativeTextPhase getCollaborativeTextPhase(@RequestParam String gameCode) {
        return this.collaborativeTextHelper.getCollaborativeTextPhase(gameCode);
    }

    @GetMapping("/collaborativeText/winner")
    @ResponseBody
    public List<TextSubmission> getWinningSubmission(@RequestParam String gameCode) {
        return this.collaborativeTextHelper.getWinningSubmissions(gameCode);
    }

    @GetMapping("/collaborativeText/available")
    @ResponseBody
    public List<TextSubmission> getAvailableSubmissions(@RequestParam String gameCode,
                                                        @RequestParam String playerId,
                                                        @RequestParam(defaultValue = "2") int requestedCount,
                                                        @RequestParam (required = false) String outcomeTypeId,
                                                        @RequestParam(defaultValue = "false") boolean showNewSubmissions) {
        return this.collaborativeTextHelper.getAvailableSubmissionsForPlayer(gameCode, playerId, requestedCount, outcomeTypeId, showNewSubmissions);
    }

    @GetMapping("/collaborativeText/outcomeType")
    @ResponseBody
    public OutcomeType getOutcomeTypeForPlayer(@RequestParam String gameCode, @RequestParam String playerId) {
        return this.collaborativeTextHelper.getOutcomeTypeForPlayer(gameCode, playerId);
    }

    @GetMapping("/collaborativeText/phaseInfo")
    @ResponseBody
    public CollaborativeTextPhaseInfo getCollaborativeTextPhaseInfo(@RequestParam String gameCode) {
        return this.collaborativeTextPhaseInfoHelper.getCollaborativeTextPhaseInfo(gameCode);
    }

    @GetMapping("/collaborativeText/outcomeTypes")
    @ResponseBody
    public List<OutcomeType> getOutcomeTypes(@RequestParam String gameCode, @RequestParam String playerId) {
        return this.collaborativeTextHelper.getOutcomeTypes(gameCode, playerId);
    }

    @GetMapping("/collaborativeText/voting")
    @ResponseBody
    public List<TextSubmission> getVotingSubmissions(@RequestParam String gameCode, @RequestParam String playerId) {
        return this.votingHelper.getVotingSubmissionsForPlayer(gameCode, playerId);
    }

    @PostMapping("/collaborativeText/votes")
    @ResponseBody
    public CollaborativeTextPhase submitPlayerVotes(@RequestBody List<PlayerVote> playerVotes, @RequestParam String gameCode) {
        return this.votingHelper.submitPlayerVotes(gameCode, playerVotes);
    }

    @GetMapping("/collaborativeText/repercussionTypes")
    @ResponseBody
    public List<RepercussionTypeOption> getPlayerRepercussionTypes(@RequestParam String gameCode, @RequestParam String authorId) {
        return this.collaborativeTextHelper.getPlayerRepercussionTypes(gameCode, authorId);
    }
}
