package com.booking.booking.booking

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.MDC
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import java.util.UUID

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)   // run before security, so even 401s get an ID
class CorrelationIdFilter : OncePerRequestFilter() {

    override fun doFilterInternal(
        req: HttpServletRequest,
        res: HttpServletResponse,
        chain: FilterChain
    ) {
        // Reuse the caller's ID (e.g. from your Flutter app) if it looks safe, otherwise make one.
        // The check stops someone injecting fake log lines through this header.
        val incoming = req.getHeader(HEADER)
        val cid = if (incoming != null && SAFE.matches(incoming)) incoming else UUID.randomUUID()
            .toString()

        MDC.put("cid", cid)              // every log line on this thread now includes it
        res.setHeader(HEADER, cid)       // the caller can quote it in a bug report
        try {
            chain.doFilter(req, res)
        } finally {
            MDC.remove("cid")            // threads are reused: never leak the ID into the next request
        }
    }

    companion object {
        const val HEADER = "X-Correlation-Id"
        private val SAFE = Regex("[A-Za-z0-9-]{1,64}")
    }
}
