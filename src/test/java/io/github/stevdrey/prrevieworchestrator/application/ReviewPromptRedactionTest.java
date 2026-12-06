package io.github.stevdrey.prrevieworchestrator.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ReviewPromptRedactionTest {
    private final ReviewPromptRedaction redaction = new ReviewPromptRedaction(null);

    @ParameterizedTest
    @ValueSource(strings = {
        "Requests use Bearer authentication without validating the issuer.",
        "// Bearer credentials are validated by the gateway.",
        "Bearer authentication."
    })
    void bearerProseIsNotACredential(String text) {
        assertFalse(redaction.containsSecret(text));
        assertFalse(redaction.containsRecognizableSecret(text));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "Authorization: Bearer eyJhbGciOi.eyJzdWIiOi.c2lnbmF0dXJl",
        "Bearer syntheticFixture0123456789",
        "bearer abcdefgh_ijklmnop"
    })
    void bearerTokenValuesRemainRecognizable(String text) {
        assertTrue(redaction.containsRecognizableSecret(text));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "AWS_SECRET_ACCESS_KEY=syntheticFixture+/0123456789 # configuration",
        "aws_secret_access_key = syntheticFixture+/0123456789",
        "aws.secretAccessKey: syntheticFixture+/0123456789",
        "{\"aws_secret_access_key\": \"syntheticFixture+/0123456789\"}",
        "export GITHUB_TOKEN=syntheticFixture0123456789",
        "password: synthetic fixture passphrase",
        "database: {user: sample, password: syntheticFixture}",
        "PASSWORD=synthetic(fixture)",
        "String password = \"syntheticFixture0123456789\";",
        "password: |\n  syntheticFixture0123456789",
        "password: |2- # fixture\n  syntheticFixture0123456789",
        "password: r'''syntheticPlainHead\n  syntheticPlainContinuation",
        "credentials: {token: \"first\", password: \"syntheticHead\n  syntheticContinuation\"}",
        "credentials: {password: \"first \\\"value\", token: 'synthetic ''quoted'' head\n  syntheticContinuation'}",
        "credentials: {token: 'literal backslash\\', password: \"syntheticHead\n  syntheticContinuation\"}",
        "credentials: {note: \"Example password: 'placeholder\", token: 'syntheticHead\n  syntheticContinuation'}",
        "credentials: {password: 'closed', note: 'Example token: \"\"placeholder\"', api_key: \"syntheticHead\n  syntheticContinuation\"}",
        "const settings = { password: 'syntheticHead it\\'s here\\\nsyntheticContinuation' };",
        "{ password: 'syntheticHead it\\'s here\\\nsyntheticContinuation' }",
        "const settings = { password: `syntheticHead\nsyntheticContinuation` };",
        "[ { password: `syntheticHead\nsyntheticContinuation` } ];",
        "[ { quoteMatcher: /[']/g, password: `syntheticHead\nsyntheticContinuation` } ];",
        "const settings = { quoteMatcher: /['\"]/g, password: 'syntheticHead\\\nsyntheticContinuation' };",
        "const settings = { quoteMatcher: /[/'\"]/g, password: 'syntheticHead\\\nsyntheticContinuation' };",
        "const settings = { /* Example: ' placeholder */ password: 'syntheticHead\\\nsyntheticContinuation' };",
        "const settings = { ratio: itemCount / batchSize, password: 'syntheticHead\\\nsyntheticContinuation' };",
        "const settings = { ratio: metrics.return / samples, password: 'syntheticHead/path\\\nsyntheticContinuation' };",
        "const settings = { ratio: metrics?. /* property */ return / samples, password: 'syntheticHead/path\\\nsyntheticContinuation' };",
        "function rule() { return /['\"]/; } const settings = { password: 'syntheticHead\\\nsyntheticContinuation' };",
        "credentials: {note: info-'quoted, password: 'syntheticHead\n  syntheticContinuation'}",
        "credentials: {note: &hint \"Example password: 'placeholder\", token: 'syntheticHead\n  syntheticContinuation'}",
        "credentials: {password: &fixture 'syntheticHead\n  syntheticContinuation'}",
        "credentials: {password: !!str &fixture \"syntheticHead\n  syntheticContinuation\"}",
        "credentials: {password: &fixture\n  'syntheticHead\n  syntheticContinuation'}",
        "credentials: {password: !!str &fixture # fixture comment\n  \"syntheticHead\n  syntheticContinuation\"}",
        "'password': 'synthetic ''quoted'' head\nsyntheticContinuation'",
        "\"password\": 'synthetic ''quoted'' head\nsyntheticContinuation'",
        "PASSWORD=\"synthetic first line\n synthetic second line\"",
        "PASSWORD=\"synthetic escaped \\\" quote\n synthetic second line\"",
        "password =\n    syntheticFixture();",
        "password = first fixture fragment\n    synthetic second fragment",
        "String password = \"\"\"\n    syntheticFixture0123456789\n    \"\"\";",
        "password = '''\nsyntheticFixture0123456789\n'''",
        "password = r'''\nsyntheticFixture0123456789\n'''",
        "password = BR\"\"\"\nsyntheticFixture0123456789\n\"\"\"",
        "password = rf'''\nsyntheticFixture0123456789\n'''",
        "password = r'''syntheticHead\\'''\nsyntheticContinuation'''",
        "password = '''closed''' '''syntheticHead\nsyntheticContinuation'''",
        "String password =\n    String.valueOf(\"syntheticFixture0123456789\");",
        "String password =\n    \"syntheticFixture0123456789\";",
        "String password = \"\" +\n\"syntheticContinuation\";",
        "String password = \"head\" + \"middle\" + /* fixture */\n\"syntheticContinuation\";",
        "String password = \"head\" + suffix() +\n\"syntheticContinuation\";",
        "String password = \"head\" + (\n\"syntheticContinuation\");",
        "const password = '' + // fixture\n'syntheticContinuation';",
        "String password = String.valueOf(\n\"syntheticCallArgument\");",
        "String password = String.valueOf(normalize(\n\"syntheticCallArgument\"));",
        "String password = new String(\n\"syntheticCallArgument\");",
        "String password = (\n\"syntheticCallArgument\");",
        "const token: string = decode(\n'syntheticTypedArgument');",
        "const password = prefix +\n'syntheticReferenceTail';",
        "String password = prefix\n    + \"syntheticContinuation\";",
        "String password =\n    prefix\n    + \"syntheticDeferredValue\";",
        "const token: string =\n    prefix\n    + \"syntheticDeferredValue\";",
        "const password:\n    string = 'syntheticTypedInitializer';",
        "const settings = { password:\n    'syntheticDeferredValue' };",
        "const settings = { password:\n    /* fixture */ prefix\n\n    + 'syntheticDeferredValue' };",
        "const settings = { password:\n    tokenProvider.get(), clientSecret:\n    'syntheticSiblingValue' };",
        "{\"password\":\n    \"syntheticDeferredValue\"}",
        "String password = new StringBuilder()\n    .append(\"syntheticChainedValue\").toString();",
        "const password = credentialProvider\n    ?.unwrap('syntheticChainedValue');",
        "password: first\n\n  syntheticYamlContinuation",
        "- password: first\n\n    syntheticYamlContinuation",
        "String password = prefix\n\n    // fixture comment\n    + \"syntheticContinuation\";",
        "String password = prefix\n    /* fixture\n       comment */ + \"syntheticContinuation\";",
        "String password = prefix /* fixture\n       comment */ + \"syntheticContinuation\";",
        "const password = selected\n    ?? 'syntheticContinuation';",
        "String password = prefix\n    + runtimePassword\n    + \"syntheticContinuation\";",
        "String password = config.prefix + /* join */\n\"syntheticReferenceTail\";",
        "val password: String =\n\"syntheticTypedContinuation\"",
        "password: str = r'''\nsyntheticTypedContinuation\n'''",
        "const settings = { password: decode(/* not a closer: ) */\n'syntheticCallArgument') };"
    })
    void masksNamedCredentialValues(String text) {
        assertTrue(redaction.containsSecret(text));
        assertEquals("[REDACTED]", redaction.redact(text));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "credentials: {token: \"first\", password: \"second\"}",
        "credentials: {token: 'a ''quote''', password: 'second'}",
        "credentials: {password: '''closed'''}",
        "password: string.valueOf(",
        "password: String =",
        "password = '''closed'''",
        "password = ''''''",
        "password = \"\"\"closed\"\"\" # fixture",
        "configure(password=Rb'''closed''')",
        "String password = \"first\" + \"second\"; // + in a comment",
        "String password = \"first\" + suffix();",
        "String password = String.valueOf(\"syntheticInlineArgument\");",
        "String password = normalize(scope, String.valueOf(\"syntheticInlineArgument\"));",
        "String password = \"\" + \"syntheticInlineArgument\";",
        "const password = decode('syntheticInlineArgument');",
        "const password: string = 'syntheticAnnotatedValue';",
        "String password = prefix + \"syntheticReferenceTail\";",
        "const password: string = prefix + decode('syntheticReferenceTail');",
        "val password: String? = \"syntheticAnnotatedValue\"",
        "const token: Box<string[]> | undefined = decode('syntheticAnnotatedValue');",
        "const password = 'closed'; // + in a comment",
        "const password = 'closed' + /[']/.source;",
        "credentials: {token: 'literal backslash\\', password: \"second\"}",
        "credentials: {token: 'password: \"inside the first value', password: \"second\"}",
        "credentials: {note: \"Example password: 'placeholder\", token: 'closed'}",
        "credentials: {password: 'closed'} # Example password: &placeholder",
        "[ { password: `closed` } ];",
        "'password': 'fixture backslash\\'",
        "\"password\": 'fixture backslash\\'",
        "credentials: {password: &fixture 'fixture backslash\\'}"
    })
    void masksClosedValuesWithoutRemovingTheFollowingLine(String mapping) {
        String text = mapping + "\nowner: review-team";
        assertEquals("[REDACTED]\nowner: review-team", redaction.redact(text));
    }

    @Test
    void keepsYamlSequenceMappingSiblingsAfterABlankLine() {
        assertEquals("[REDACTED]\n\n  owner: review-team",
                redaction.redact("- password: fixture\n\n  owner: review-team"));
    }

    @Test
    void keepsYamlMappingSiblingsWhenAPlainValueLooksLikeATypeAnnotation() {
        assertEquals("[REDACTED]\n\n  # fixture\n  owner: review-team",
                redaction.redact("  password: String =\n\n  # fixture\n  owner: review-team"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"password = r'''closed'''", "password = '''closed'''", "password = \"\"\"closed\"\"\""})
    void preservesIndentedTextFollowingAClosedTripleQuotedCredential(String assignment) {
        assertEquals("[REDACTED]\n    Review arithmetic.", redaction.redact(assignment + "\n    Review arithmetic."));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "var token = tokens.issueNamedContentsRead(scope);",
        "var token =\n    tokens.issueNamedContentsRead(scope);",
        "token = tokenProvider.get();",
        "token = lastToken;",
        "var password = credential.password();",
        "const options = { token: tokenProvider.get() };",
        "const options = { quoteMatcher: /['\"]/, token: tokenProvider.get() };",
        "return { password: credential.password() };",
        "String password = String.valueOf(runtimePassword);",
        "const password = decode(credentialProvider.get());",
        "const token: string = tokenProvider.get();",
        "String password = prefix + tokenProvider.get();",
        "String password = prefix\n    + tokenProvider.get();",
        "String password =\n    prefix\n    + tokenProvider.get();",
        "declare const password:\n    ReadonlyArray<string>;",
        "declare const password:\n    ReadonlyArray<string>; export { settings };",
        "// Display password:\nreturn result;",
        "const settings = { password:\n    tokenProvider.get() };",
        "const settings = { password:\n    tokenProvider.get(), enabled: true };",
        "const settings = { password:\n    /* fixture */ prefix\n\n    + tokenProvider.get() };",
        "String password = builder\n    .append(runtimeToken).toString();",
        "const password = credentialProvider\n    ?.unwrap(vault.token())\n    .resolve(scope)",
        "const token = prefix\n    + runtimeToken\nconst result = calculateTotal()",
        "const token = prefix\n    + runtimeToken\n    // join another reference\n    + tokenProvider.get()",
        "const token = prefix\n    + runtimeToken // fixture comment\nconst result = calculateTotal()",
        "String password = runtimePassword;\n    + \"Public note\"",
        "token = prefix + tokenProvider.get();",
        "const options = { password: prefix + runtimePassword, display: 'Review arithmetic' };",
        "const password = prefix + /[']/.source;",
        "const password = /['\"]/g.source;",
        "const handler = password => render('Review arithmetic');",
        "const token: string =\n    tokenProvider.get();",
        "val token: String? = tokenProvider.get()",
        "note: \"Example const password: string = 'sample';\"",
        "const password = decode(scope, /['\"]/);",
        "String password = decode(scope /* sample \"value\" */);",
        "String description = \"password = String.valueOf(\";\nReview arithmetic.",
        "String message = String.valueOf(\n\"Review arithmetic.\");",
        "token==expected"
    })
    void preservesCodeThatRefersToCredentials(String text) {
        assertFalse(redaction.containsSecret(text));
        assertEquals(text, redaction.redact(text));
    }

    @ParameterizedTest
    @CsvSource({
        "src/Settings.java, +=, //",
        "src/settings.js, ||=, //",
        "src/settings.ts, ??=, //",
        "src/settings.ts, &&=, //",
        "src/settings.py, +=, #"
    })
    void scansCompoundAssignmentOperandsAndPreservesRuntimeReferences(String path, String operator, String comment) {
        String assignment = "password " + operator;
        String literal = "\"syntheticCompoundValue\";";
        String runtime = "provider.current();";
        assertTrue(redaction.containsSecretInFile(path, assignment + " " + literal));
        assertEquals("[REDACTED]", redaction.redact(assignment + " " + literal));
        assertTrue(redaction.hasSensitiveContinuation(path, assignment, "    " + literal));
        assertEquals("[REDACTED]", redaction.redact(assignment + "\n\n    " + comment + " fixture\n    " + literal));
        assertFalse(redaction.containsSecretInFile(path, assignment + " " + runtime));
        assertFalse(redaction.containsSecretInFile(path, comment + " " + assignment + " " + literal));
        assertFalse(redaction.containsSecretInFile(path, "password == " + literal));
        assertFalse(redaction.hasSensitiveContinuation(path, assignment, "    " + runtime));
        assertEquals(assignment + "\n    " + runtime, redaction.redact(assignment + "\n    " + runtime));
    }

    @ParameterizedTest
    @ValueSource(strings = {".env.production", "service/settings.properties", "service/config.yaml"})
    void masksConfigurationValuesThatResembleSourceStatements(String path) {
        assertTrue(redaction.containsSecretInFile(path, "password=fixture(value);"));
        assertTrue(redaction.containsSecretInFile(path, "password=prefix + provider.get();"));
        assertTrue(redaction.hasSensitiveContinuation(path, "password =", "    fixture(value);"));
        assertFalse(redaction.containsSecretInFile(path, "password += \"syntax fixture\";"));
        assertFalse(redaction.hasSensitiveContinuation(path, "password +=", "    fixture(value);"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"src/settings.js", "src/settings.ts"})
    void usesSourceEscapesForABareObjectPropertyInTheDiff(String path) {
        assertTrue(redaction.startsSensitiveBlock(path, "{ password: 'syntheticHead it\\'s here\\"));
    }

    @ParameterizedTest
    @CsvSource({
        "service/client.py,token = credential_provider.issue()",
        "service/client.ts,token = tokenProvider.issue()"
    })
    void preservesCredentialReferencesWithoutASemicolonInSourceFiles(String path, String code) {
        assertFalse(redaction.containsSecretInFile(path, code));
    }
}
