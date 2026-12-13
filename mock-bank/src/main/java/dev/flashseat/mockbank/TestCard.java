package dev.flashseat.mockbank;

/**
 * The test cards, and what each one does. Any other 16-digit number behaves like {@link #APPROVE}.
 *
 * <table>
 *   <tr><td>4111 1111 1111 1111</td><td>always approved (the main test card)</td></tr>
 *   <tr><td>4000 0000 0000 0002</td><td>always declined</td></tr>
 *   <tr><td>4000 0000 0000 0119</td><td>approved, but every charge request takes 5 s (timeouts, retries)</td></tr>
 *   <tr><td>4000 0000 0000 0341</td><td>CHARGED, but the response is "lost" (HTTP 500): the refund edge case</td></tr>
 * </table>
 */
public enum TestCard {

    APPROVE, DECLINE, SLOW, LOSE_RESPONSE;

    public static TestCard of(String cardNumber) {
        return switch (cardNumber) {
            case "4000000000000002" -> DECLINE;
            case "4000000000000119" -> SLOW;
            case "4000000000000341" -> LOSE_RESPONSE;
            default -> APPROVE;
        };
    }
}
