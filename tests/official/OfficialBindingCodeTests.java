package com.poso.qqbind.official;

import static com.poso.qqbind.official.OfficialTokenTests.check;
import static com.poso.qqbind.official.OfficialTokenTests.test;

/** Fixed cross-language vectors for the six-character official binding code. */
public final class OfficialBindingCodeTests {
    public static void main(String[] args) throws Exception {
        if (args.length != 0) throw new IllegalArgumentException("No external inputs for binding code tests");
        test("routing_tag_matches_shared_vectors", () -> {
            check(OfficialBindingCode.tagForServer("33333333-3333-4333-8333-333333333333").equals("H2"));
            check(OfficialBindingCode.tagForServer("11111111-1111-4111-8111-111111111111").equals("BP"));
            check(OfficialBindingCode.tagForServer("ABC-def").equals("Z7"));
        });
        test("normalization_is_uppercase_crockford_with_aliases", () -> {
            check(OfficialBindingCode.normalize("h2k7m2").equals("H2K7M2"));
            check(OfficialBindingCode.normalize("o1il00").equals("011100"));
            check(OfficialBindingCode.normalize("K7M2QO").equals("K7M2Q0"));
            check(OfficialBindingCode.normalize("K7M2QI").equals("K7M2Q1"));
            check(OfficialBindingCode.normalize("K7M2QL").equals("K7M2Q1"));
            check(OfficialBindingCode.normalize("12345") == null);
            check(OfficialBindingCode.normalize("1234567") == null);
            check(OfficialBindingCode.normalize("12345U") == null);
            check(OfficialBindingCode.normalize("１２３４５６") == null);
            check(OfficialBindingCode.normalize("123456 ") == null);
        });
        test("random_codes_carry_server_tag_and_four_random_characters", () -> {
            String tag = OfficialBindingCode.tagForServer("33333333-3333-4333-8333-333333333333");
            for (int i = 0; i < 200; i++) {
                String code = OfficialBindingCode.randomCode("33333333-3333-4333-8333-333333333333");
                check(code.matches("[0-9A-HJKMNP-TV-Z]{6}"));
                check(code.startsWith(tag) && OfficialBindingCode.normalize(code).equals(code));
            }
        });
        System.out.println("Official binding code tests passed");
    }
}
