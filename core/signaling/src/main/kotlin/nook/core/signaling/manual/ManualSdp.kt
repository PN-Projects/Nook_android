package nook.core.signaling.manual

import nook.core.protocol.signaling.IceCandidate
import nook.core.protocol.signaling.SignalingBodies

/**
 * Non-trickle descriptions for manual signaling (ADR-116): the candidates this phone gathered go into its own
 * description as `a=candidate:` lines, so one envelope carries everything the partner needs and no Candidate message
 * follows. WebRTC reads candidates in a remote description as if they had trickled.
 *
 * - Each candidate goes at the end of the media section whose `a=mid:` equals its mid; without such a section, the
 *   section at its m-line index; without either it is dropped.
 * - Only well-formed lines are taken: they start with `candidate:`, hold no line break, and are at most
 *   [SignalingBodies.MAX_CANDIDATE_BYTES] bytes. They are this phone's own engine's, but nothing may inject a line
 *   into a signed description.
 * - At most [SignalingBodies.MAX_CANDIDATES] candidates, and the description stays within
 *   [SignalingBodies.MAX_SDP_BYTES] UTF-8 bytes: candidates that would not fit are dropped, in order, so the first
 *   ones gathered (host, then server reflexive, then relay) are kept.
 *
 * The session-level lines, the fingerprint and the ICE credentials are untouched, so the signed fingerprint still
 * binds (PROTOCOL.md section 3 step 5). O(n + k·s) for n description lines, k candidates and s media sections.
 */
object ManualSdp {
    private const val CANDIDATE = "candidate:"
    private const val MID = "a=mid:"
    private const val MEDIA = "m="
    private const val CRLF = "\r\n"

    /** [sdp] with [candidates] added, or [sdp] unchanged when none can be added. */
    fun withCandidates(
        sdp: String,
        candidates: List<IceCandidate>,
        maxBytes: Int = SignalingBodies.MAX_SDP_BYTES,
    ): String {
        val lines = sdp.split('\n').map { it.removeSuffix("\r") }.toMutableList()
        if (lines.lastOrNull()?.isEmpty() == true) lines.removeAt(lines.lastIndex)
        val starts = lines.indices.filter { lines[it].startsWith(MEDIA) }
        if (starts.isEmpty()) return sdp
        val mids = starts.mapIndexed { section, start ->
            val end = starts.getOrNull(section + 1) ?: lines.size
            (start until end).firstOrNull { lines[it].startsWith(MID) }?.let { lines[it].substring(MID.length) }
        }
        val added = place(candidates, mids, byteSize(lines), maxBytes)
        if (added.all { it.isEmpty() }) return sdp
        val out = StringBuilder(sdp.length + added.sumOf { section -> section.sumOf { it.length + CRLF.length } })
        var section = -1
        lines.forEachIndexed { index, line ->
            if (section + 1 < starts.size && starts[section + 1] == index) section++
            out.append(line).append(CRLF)
            val nextStart = starts.getOrNull(section + 1) ?: lines.size
            if (section >= 0 && index == nextStart - 1) added[section].forEach { out.append(it).append(CRLF) }
        }
        return out.toString()
    }

    /**
     * Which candidates go where: well-formed ones whose section exists, in order, while fewer than 16 are taken and
     * the description stays within [maxBytes]. O(k·s).
     */
    private fun place(
        candidates: List<IceCandidate>,
        mids: List<String?>,
        baseBytes: Int,
        maxBytes: Int,
    ): List<List<String>> {
        val added = List(mids.size) { ArrayList<String>() }
        var bytes = baseBytes
        var taken = 0
        candidates.filter { wellFormed(it.line) }.forEach { candidate ->
            val section = mids.indexOf(candidate.mid).takeIf { it >= 0 }
                ?: candidate.mLineIndex.takeIf { it in mids.indices }
            val line = "a=" + candidate.line
            val cost = line.toByteArray(Charsets.UTF_8).size + CRLF.length
            if (section != null && taken < SignalingBodies.MAX_CANDIDATES && bytes + cost <= maxBytes) {
                added[section] += line
                bytes += cost
                taken++
            }
        }
        return added
    }

    private fun wellFormed(line: String): Boolean =
        line.startsWith(CANDIDATE) && '\r' !in line && '\n' !in line &&
            line.toByteArray(Charsets.UTF_8).size <= SignalingBodies.MAX_CANDIDATE_BYTES

    private fun byteSize(lines: List<String>): Int = lines.sumOf { it.toByteArray(Charsets.UTF_8).size + CRLF.length }
}
