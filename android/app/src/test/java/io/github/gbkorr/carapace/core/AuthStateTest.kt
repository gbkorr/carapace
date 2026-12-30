package io.github.gbkorr.carapace.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AuthStateTest {
    @get:Rule val tmp = TemporaryFolder()
    private var now = 10_000_000L
    private val token get() = File(tmp.root, "oauth-token")
    private fun state() = AuthState(File(tmp.root, "auth.json"), token, clock = { now })
    private fun saveToken(mtime: Long) { token.writeText("x"); token.setLastModified(mtime) }

    @Test fun rejectedThenClearedByOkTurn() {
        saveToken(5_000_000)
        val a = state()
        assertFalse(a.rejected)
        a.reportRejected("Failed to authenticate: OAuth token revoked. sk-ant-oat01-SECRET", "turn", launchedAt = 6_000_000)
        assertTrue(a.rejected)
        assertEquals("Failed to authenticate: OAuth token revoked. [redacted]", a.snapshot().message)
        // kept across restarts
        assertTrue(state().rejected)
        now += 1000
        a.reportOk("turn", launchedAt = 7_000_000)
        assertFalse(a.rejected)
        assertFalse(state().rejected)
    }

    @Test fun reportsAboutAnOlderTokenAreIgnored() {
        saveToken(5_000_000)
        val a = state()
        a.reportRejected("revoked", "turn", launchedAt = 4_000_000) // started before the token was saved
        assertFalse(a.rejected)
        a.reportRejected("revoked", "turn", launchedAt = 5_000_000)
        assertTrue(a.rejected)
        a.reportOk("turn", launchedAt = 4_000_000) // an old process can't clear it either
        assertTrue(a.rejected)
    }

    @Test fun newTokenOrSignOutForgetsIt() {
        saveToken(5_000_000)
        val a = state()
        a.reportRejected("revoked", "check")
        assertTrue(a.rejected)
        // A new token written later than the verdict: the verdict no longer applies, even before tokenChanged().
        saveToken(now + 5000)
        assertFalse(a.rejected)
        a.reportRejected("revoked", "check")
        assertTrue(a.rejected)
        a.tokenChanged()
        assertFalse(a.rejected)
        a.reportRejected("revoked", "check")
        token.delete()
        assertFalse(a.rejected) // no token: nothing to reject
        a.reportRejected("revoked", "check")
        assertNull(a.snapshot().source.takeIf { a.rejected })
    }

    @Test fun tokenCheckVerdicts() {
        assertEquals(TokenCheck.Verdict.Ok, TokenCheck.verdict(200, "{\"data\":[]}"))
        val revoked = """{"type":"error","error":{"type":"authentication_error","message":"OAuth access token has been revoked."},"request_id":"req_1"}"""
        assertEquals(TokenCheck.Verdict.Rejected("OAuth access token has been revoked."), TokenCheck.verdict(401, revoked))
        assertTrue(TokenCheck.verdict(401, """{"type":"error","error":{"type":"authentication_error","message":"OAuth token has expired."}}""") is TokenCheck.Verdict.Rejected)
        // A 401 that doesn't say the token is bad, a 403, a 429, garbage: nothing to go on.
        assertTrue(TokenCheck.verdict(401, """{"type":"error","error":{"type":"authentication_error","message":"OAuth authentication is currently not supported."}}""") is TokenCheck.Verdict.Unknown)
        assertTrue(TokenCheck.verdict(403, """{"type":"error","error":{"type":"permission_error","message":"scope"}}""") is TokenCheck.Verdict.Unknown)
        assertTrue(TokenCheck.verdict(429, "{}") is TokenCheck.Verdict.Unknown)
        assertTrue(TokenCheck.verdict(500, "<html>") is TokenCheck.Verdict.Unknown)
    }

    @Test fun tokenCheckRunUpdatesState() {
        saveToken(5_000_000)
        val a = state()
        assertTrue(a.checkDue(60_000))
        TokenCheck.run(a) { 401 to """{"type":"error","error":{"type":"authentication_error","message":"OAuth access token has been revoked."}}""" }
        assertTrue(a.rejected)
        assertEquals("check", a.snapshot().source)
        assertEquals("rejected", a.snapshot().checkResult)
        assertFalse(a.checkDue(60_000))
        now += 61_000
        assertTrue(a.checkDue(60_000))
        TokenCheck.run(a) { throw java.io.IOException("offline") }
        assertTrue(a.rejected) // a failed check changes nothing
        assertEquals("unknown: IOException", a.snapshot().checkResult)
        TokenCheck.run(a) { 200 to "{}" }
        assertFalse(a.rejected)
    }

    @Test fun resultSignals() {
        val revoked = StreamJson.parse("""{"type":"result","subtype":"success","is_error":true,"api_error_status":401,"api_error_type":"authentication_error","api_error":"token_revoked","result":"Failed to authenticate: OAuth token revoked.","terminal_reason":"api_error"}""") as ClaudeLine.Result
        assertTrue(AuthSignal.isAuthFailure(revoked))
        assertFalse(AuthSignal.isOk(revoked))
        assertEquals("Failed to authenticate: OAuth token revoked.", revoked.text)
        val ok = StreamJson.parse("""{"type":"result","subtype":"success","is_error":false,"result":"hi"}""") as ClaudeLine.Result
        assertTrue(AuthSignal.isOk(ok))
        assertFalse(AuthSignal.isAuthFailure(ok))
        val other = StreamJson.parse("""{"type":"result","subtype":"success","is_error":true,"api_error_status":529,"result":"Overloaded"}""") as ClaudeLine.Result
        assertFalse(AuthSignal.isAuthFailure(other))
        assertFalse(AuthSignal.isOk(other))
    }
}
