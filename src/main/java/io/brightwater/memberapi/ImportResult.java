package io.brightwater.memberapi;

public record ImportResult(
        int rowsSeen,
        int membersAdded,
        int membersUpdated,
        int membersUnchanged,
        int claimsSeen,
        int claimsAdded,
        int claimsUpdated,
        int claimsDuplicates,
        int rejectedRows,
        int conflictTies) {
}
