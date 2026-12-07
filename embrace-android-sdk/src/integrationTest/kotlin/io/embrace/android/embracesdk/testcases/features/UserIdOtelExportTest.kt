package io.embrace.android.embracesdk.testcases.features

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.internal.toStringMap
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.opentelemetry.kotlin.semconv.UserAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * In OTel-only delivery the user identifier must reach the OTel exporters, because Embrace's own envelope
 * metadata (where it used to live) is never sent. The identifier is exported as `user.id` on every span and log. (The
 * user name and email are stamped on the session span separately, as `emb.user.*`; that is not checked here.)
 */
@RunWith(AndroidJUnit4::class)
internal class UserIdOtelExportTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule()

    @Suppress("DEPRECATION") // log body
    @Test
    fun `user identifier is exported as user id on spans, logs and the session span`() {
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    embrace.setUserIdentifier("pseudo-123")
                    embrace.startSpan("after-login").stop()
                    embrace.logMessage("after login", Severity.INFO)
                }
            },
            otelExportAssertion = {
                val span = awaitSpans(1) { it.name == "after-login" }.single()
                assertEquals("pseudo-123", span.attributes.toStringMap()[UserAttributes.USER_ID])

                val log = awaitLogs(1) { it.body.asString() == "after login" }.single()
                assertEquals("pseudo-123", log.attributes.toStringMap()[UserAttributes.USER_ID])

                val session = awaitSpans(1) { it.name == "emb-session" }.single()
                val sessionAttrs = session.attributes.toStringMap()
                assertEquals("pseudo-123", sessionAttrs[UserAttributes.USER_ID])
            }
        )
    }

    @Suppress("DEPRECATION") // log body
    @Test
    fun `cleared user identifier is not exported`() {
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    embrace.setUserIdentifier("pseudo-123")
                    embrace.clearUserIdentifier()
                    embrace.startSpan("after-logout").stop()
                    embrace.logMessage("after logout", Severity.INFO)
                }
            },
            otelExportAssertion = {
                val span = awaitSpans(1) { it.name == "after-logout" }.single()
                assertFalse(span.attributes.toStringMap().containsKey(UserAttributes.USER_ID))
                val log = awaitLogs(1) { it.body.asString() == "after logout" }.single()
                assertFalse(log.attributes.toStringMap().containsKey(UserAttributes.USER_ID))
                val session = awaitSpans(1) { it.name == "emb-session" }.single()
                assertFalse(session.attributes.toStringMap().containsKey(UserAttributes.USER_ID))
            }
        )
    }

    @Test
    fun `a stored user identifier is on every session span without being set again`() {
        testRule.runTest(
            setupAction = {
                getStore().edit { putString("io.embrace.userid", "pseudo-123") }
            },
            testCaseAction = {
                recordSession()
                recordSession()
            },
            otelExportAssertion = {
                val sessions = awaitSpans(2) { it.name == "emb-session" }
                sessions.forEach { assertEquals("pseudo-123", it.attributes.toStringMap()[UserAttributes.USER_ID]) }
            }
        )
    }

    @Test
    fun `user identifier cleared during a session that started with it is not on that session span`() {
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    embrace.setUserIdentifier("pseudo-123")
                }
                recordSession {
                    embrace.clearUserIdentifier()
                }
            },
            otelExportAssertion = {
                val sessions = awaitSpans(2) { it.name == "emb-session" }
                assertEquals("pseudo-123", sessions[0].attributes.toStringMap()[UserAttributes.USER_ID])
                assertFalse(sessions[1].attributes.toStringMap().containsKey(UserAttributes.USER_ID))
            }
        )
    }
}
