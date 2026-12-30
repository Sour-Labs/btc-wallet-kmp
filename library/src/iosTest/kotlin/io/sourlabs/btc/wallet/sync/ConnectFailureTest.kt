package io.sourlabs.btc.wallet.sync

import io.ktor.client.engine.darwin.DarwinHttpRequestException
import platform.Foundation.NSError
import platform.Foundation.NSURLErrorDataNotAllowed
import platform.Foundation.NSURLErrorDomain
import platform.Foundation.NSURLErrorInternationalRoamingOff
import platform.Foundation.NSURLErrorNetworkConnectionLost
import platform.Foundation.NSURLErrorNotConnectedToInternet
import platform.Foundation.NSURLErrorTimedOut
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConnectFailureTest {

    private fun failure(code: Long) =
        DarwinHttpRequestException(NSError.errorWithDomain(NSURLErrorDomain, code, null))

    @Test
    fun aDeviceWithNoUsableNetworkIsAConnectFailure() {
        assertTrue(failure(NSURLErrorNotConnectedToInternet).isPlatformConnectFailure())
        assertTrue(failure(NSURLErrorDataNotAllowed).isPlatformConnectFailure())
        assertTrue(failure(NSURLErrorInternationalRoamingOff).isPlatformConnectFailure())
    }

    @Test
    fun aRequestThatMayHaveArrivedIsNot() {
        assertFalse(failure(NSURLErrorNetworkConnectionLost).isPlatformConnectFailure())
        assertFalse(failure(NSURLErrorTimedOut).isPlatformConnectFailure())
    }
}
