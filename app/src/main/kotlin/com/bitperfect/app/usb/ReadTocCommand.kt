package com.bitperfect.app.usb

import android.hardware.usb.UsbEndpoint
import com.bitperfect.core.UsbDebugLogger
import com.bitperfect.core.models.AudioLeadOutSource
import com.bitperfect.core.models.DiscToc
import com.bitperfect.core.models.TocEntry
import com.bitperfect.core.utils.AppLogger
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ReadTocCommand(
    private val transport: UsbTransport,
    private val outEndpoint: UsbEndpoint?,
    private val inEndpoint: UsbEndpoint?,
    private val interfaceSubclass: Int? = null
) {
    @Volatile
    var lastDiagnostics: String? = null
        private set

    @Volatile
    var usedStrategyName: String? = null
        private set

    private data class TocReadStrategy(
        val name: String,
        val msf: Boolean,
        val headerFirst: Boolean,
        val cbLength: Int
    )

    private data class SenseInfo(
        val senseKey: Int,
        val asc: Int,
        val ascq: Int
    ) {
        fun formatHex(): String =
            "SK=0x%02X ASC=0x%02X ASCQ=0x%02X".format(senseKey, asc, ascq)
    }

    private sealed class CswOutcome {
        data class Valid(val status: Byte, val residue: Int) : CswOutcome()
        data class NeedsReset(val reason: String) : CswOutcome()
    }

    private sealed class RawTocTransferOutcome {
        data class Success(val data: ByteArray, val bytesRead: Int) : RawTocTransferOutcome()
        data class CommandFailed(val cswStatus: Byte, val sense: SenseInfo?, val reason: String) : RawTocTransferOutcome()
        data class ShortData(val reason: String) : RawTocTransferOutcome()
        data class TransportError(val reason: String, val needsReset: Boolean) : RawTocTransferOutcome()
    }

    private sealed class ParseResult {
        data class Valid(val result: Pair<DiscToc, ByteArray>) : ParseResult()
        data class IncompleteOrTruncated(val reason: String) : ParseResult()
        data class ValidationError(val reason: String) : ParseResult()
    }

    fun execute(): Pair<DiscToc, ByteArray>? {
        usedStrategyName = null
        val strategies = buildStrategies()
        val traces = mutableListOf<String>()

        for ((index, strategy) in strategies.withIndex()) {
            val (parsed, traceReason, stopFallbacks) = tryStrategy(strategy)
            if (parsed != null) {
                usedStrategyName = strategy.name
                lastDiagnostics = "OK via ${strategy.name}"
                if (index > 0) {
                    AppLogger.i(TAG, "READ TOC succeeded on fallback strategy ${strategy.name} after: ${traces.joinToString("; ")}")
                }
                UsbDebugLogger.log("READ TOC succeeded via ${strategy.name}")
                return parsed
            }
            traces.add("${strategy.name}: $traceReason")
            if (stopFallbacks) {
                break
            }
        }

        lastDiagnostics = traces.joinToString(" | ")
        AppLogger.e(TAG, "All READ TOC strategies failed: $lastDiagnostics")
        UsbDebugLogger.log("READ TOC failed: $lastDiagnostics")
        return null
    }

    private fun buildStrategies(): List<TocReadStrategy> {
        val standardOrder = listOf(
            TocReadStrategy("LBA-1Stage-CB10", msf = false, headerFirst = false, cbLength = 10),
            TocReadStrategy("LBA-2Stage-CB10", msf = false, headerFirst = true, cbLength = 10),
            TocReadStrategy("MSF-2Stage-CB10", msf = true, headerFirst = true, cbLength = 10),
            TocReadStrategy("MSF-1Stage-CB10", msf = true, headerFirst = false, cbLength = 10),
            TocReadStrategy("LBA-2Stage-CB12", msf = false, headerFirst = true, cbLength = 12),
            TocReadStrategy("MSF-2Stage-CB12", msf = true, headerFirst = true, cbLength = 12)
        )
        return if (interfaceSubclass == USB_SUBCLASS_ATAPI) {
            listOf(
                TocReadStrategy("LBA-1Stage-CB10", msf = false, headerFirst = false, cbLength = 10),
                TocReadStrategy("LBA-2Stage-CB12", msf = false, headerFirst = true, cbLength = 12),
                TocReadStrategy("LBA-2Stage-CB10", msf = false, headerFirst = true, cbLength = 10),
                TocReadStrategy("MSF-2Stage-CB12", msf = true, headerFirst = true, cbLength = 12),
                TocReadStrategy("MSF-2Stage-CB10", msf = true, headerFirst = true, cbLength = 10),
                TocReadStrategy("MSF-1Stage-CB10", msf = true, headerFirst = false, cbLength = 10)
            )
        } else {
            standardOrder
        }
    }

    private fun tryStrategy(strategy: TocReadStrategy): Triple<Pair<DiscToc, ByteArray>?, String, Boolean> {
        var outcome = executeStrategyTransfer(strategy)
        // If drive reported Unit Attention (SK=0x06), queryRequestSense() just cleared it; retry this strategy once.
        if (outcome is RawTocTransferOutcome.CommandFailed && outcome.sense?.senseKey == 0x06) {
            AppLogger.w(TAG, "${strategy.name} hit Unit Attention (${outcome.sense.formatHex()}); retrying after sense clear")
            outcome = executeStrategyTransfer(strategy)
        }

        return when (outcome) {
            is RawTocTransferOutcome.Success -> {
                when (val parsed = parseStandardToc(outcome.data, outcome.bytesRead, strategy.msf)) {
                    is ParseResult.Valid -> Triple(parsed.result, "OK", false)
                    is ParseResult.IncompleteOrTruncated -> Triple(null, parsed.reason, false)
                    is ParseResult.ValidationError -> Triple(null, parsed.reason, true)
                }
            }
            is RawTocTransferOutcome.CommandFailed -> Triple(null, outcome.reason, false)
            is RawTocTransferOutcome.ShortData -> Triple(null, outcome.reason, false)
            is RawTocTransferOutcome.TransportError -> Triple(null, outcome.reason, false)
        }
    }

    private fun executeStrategyTransfer(strategy: TocReadStrategy): RawTocTransferOutcome {
        if (!strategy.headerFirst) {
            return readStandardTocRaw(
                allocLen = STANDARD_TOC_MAX_BYTES,
                msf = strategy.msf,
                cbLength = strategy.cbLength
            )
        }

        // Stage 1: Request 4-byte TOC header (Hi == Di == 4, avoids ATAPI bridge residue STALLs)
        val headerOutcome = readStandardTocRaw(
            allocLen = 4,
            msf = strategy.msf,
            cbLength = strategy.cbLength
        )
        val headerSuccess = when (headerOutcome) {
            is RawTocTransferOutcome.Success -> headerOutcome
            else -> return headerOutcome
        }
        if (headerSuccess.bytesRead < 4) {
            return RawTocTransferOutcome.ShortData("Header stage returned ${headerSuccess.bytesRead}B")
        }

        val tocLength = ((headerSuccess.data[0].toInt() and 0xFF) shl 8) or
            (headerSuccess.data[1].toInt() and 0xFF)
        if (tocLength < 2 || tocLength > STANDARD_TOC_MAX_BYTES - 2) {
            return RawTocTransferOutcome.ShortData("Header stage invalid tocLength=$tocLength")
        }
        val exactLen = tocLength + 2

        // Stage 2: Request exact TOC byte length (Hi == Di == exactLen)
        return readStandardTocRaw(
            allocLen = exactLen,
            msf = strategy.msf,
            cbLength = strategy.cbLength
        )
    }

    private fun buildReadTocCbw(
        tag: Int,
        allocLen: Int,
        msf: Boolean,
        format: Int,
        session: Int,
        cbLength: Int
    ): ByteArray {
        val cbw = ByteArray(31)
        val buffer = ByteBuffer.wrap(cbw).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(CBW_SIGNATURE) // dCBWSignature
        buffer.putInt(tag)           // dCBWTag
        buffer.putInt(allocLen)      // dCBWDataTransferLength
        buffer.put(0x80.toByte())    // bmCBWFlags: 0x80 for IN
        buffer.put(0)                // bCBWLUN
        buffer.put(cbLength.toByte())// bCBWCBLength (10 or 12)

        // SCSI READ TOC/PMA/ATIP Command Block
        buffer.put(0x43)                             // Opcode: READ TOC/PMA/ATIP
        buffer.put(if (msf) 0x02.toByte() else 0x00) // MSF bit
        buffer.put((format and 0x0F).toByte())       // Format
        buffer.put(0)                                // Reserved
        buffer.put(0)                                // Reserved
        buffer.put(0)                                // Reserved
        buffer.put((session and 0xFF).toByte())      // Track/Session Number
        buffer.put((allocLen shr 8).toByte())        // Allocation Length MSB
        buffer.put((allocLen and 0xFF).toByte())     // Allocation Length LSB
        buffer.put(0)                                // Control (bytes 10..11 remain 0 when cbLength=12)
        return cbw
    }

    private fun readStandardTocRaw(
        allocLen: Int,
        msf: Boolean,
        cbLength: Int
    ): RawTocTransferOutcome {
        val tag = transport.nextTag()
        val cbw = buildReadTocCbw(
            tag = tag,
            allocLen = allocLen,
            msf = msf,
            format = 0x00,
            session = 0,
            cbLength = cbLength
        )

        // Phase 1: Send CBW
        val cbwTransferred = transport.transferOut(outEndpoint, cbw, cbw.size, USB_TIMEOUT_MS)
        if (cbwTransferred < 0) {
            AppLogger.e(TAG, "Failed to send CBW ($cbwTransferred)")
            val haltCleared = transport.clearStallAfterTransferFailure(outEndpoint, isIn = false)
            if (!haltCleared) {
                recoverBotAndClearUnitAttention()
            }
            return RawTocTransferOutcome.TransportError("CBW send failed ($cbwTransferred)", needsReset = !haltCleared)
        }

        // Phase 2: Read TOC data (with continuation reads if fragmented across USB packets)
        val tocData = ByteArray(allocLen)
        var totalTocRead = transport.transferIn(inEndpoint, tocData, allocLen, USB_TIMEOUT_MS)
        if (totalTocRead < 0) {
            AppLogger.w(TAG, "READ TOC data phase failed ($totalTocRead, allocLen=$allocLen); clearing Bulk-In halt")
            val haltCleared = transport.clearStallAfterTransferFailure(inEndpoint, isIn = true)
            if (!haltCleared) {
                recoverBotAndClearUnitAttention()
                return RawTocTransferOutcome.TransportError("Data stall clear failed ($totalTocRead)", needsReset = true)
            }
            return handleFailedDataPhaseCsw(tag, "Data transfer failed ($totalTocRead)")
        }

        if (isInlineCsw(tocData, totalTocRead, tag)) {
            return handleInlineCsw(tocData[12], "Inline CSW in data phase")
        }

        while (totalTocRead in 1 until allocLen) {
            val targetBytes = if (totalTocRead >= 2) {
                val claimedLen = ((tocData[0].toInt() and 0xFF) shl 8) or (tocData[1].toInt() and 0xFF)
                if (claimedLen >= 2) minOf(claimedLen + 2, allocLen) else minOf(4, allocLen)
            } else {
                minOf(4, allocLen)
            }
            if (totalTocRead >= targetBytes) break

            val chunk = transport.transferIn(
                inEndpoint,
                tocData,
                totalTocRead,
                targetBytes - totalTocRead,
                USB_TIMEOUT_MS
            )
            if (chunk < 0) {
                AppLogger.w(TAG, "READ TOC continuation failed ($chunk at $totalTocRead/$targetBytes); clearing Bulk-In halt")
                val haltCleared = transport.clearStallAfterTransferFailure(inEndpoint, isIn = true)
                if (!haltCleared) {
                    recoverBotAndClearUnitAttention()
                    return RawTocTransferOutcome.TransportError("Continuation stall clear failed ($chunk)", needsReset = true)
                }
                break
            }
            if (chunk == 0) break
            totalTocRead += chunk
        }

        if (totalTocRead < 4) {
            AppLogger.e(TAG, "Failed to read TOC data: only $totalTocRead bytes received")
            return when (val cswOutcome = readAndValidateCsw(tag)) {
                is CswOutcome.NeedsReset -> {
                    recoverBotAndClearUnitAttention()
                    RawTocTransferOutcome.TransportError("Short TOC ($totalTocRead B) + ${cswOutcome.reason}", needsReset = true)
                }
                is CswOutcome.Valid -> {
                    if (cswOutcome.status == CSW_STATUS_FAILED) {
                        val sense = queryRequestSense()
                        RawTocTransferOutcome.CommandFailed(cswOutcome.status, sense, "Short TOC ($totalTocRead B), CSW=0x01${sense?.let { " (${it.formatHex()})" } ?: ""}")
                    } else {
                        RawTocTransferOutcome.ShortData("Short TOC: $totalTocRead bytes (CSW=0x${cswOutcome.status})")
                    }
                }
            }
        }

        AppLogger.d(TAG, "RAW TOC: ${tocData.take(totalTocRead).joinToString(" ") { "%02x".format(it) }}")

        // Phase 3: Read & validate CSW (with Bulk-IN stall recovery per BOT §6.7.2 Case 5)
        return when (val cswOutcome = readAndValidateCsw(tag)) {
            is CswOutcome.NeedsReset -> {
                recoverBotAndClearUnitAttention()
                RawTocTransferOutcome.TransportError(cswOutcome.reason, needsReset = true)
            }
            is CswOutcome.Valid -> {
                when (cswOutcome.status) {
                    CSW_STATUS_SUCCESS -> RawTocTransferOutcome.Success(tocData, totalTocRead)
                    CSW_STATUS_FAILED -> {
                        AppLogger.e(TAG, "CSW indicates command failure: status=${cswOutcome.status}")
                        val sense = queryRequestSense()
                        RawTocTransferOutcome.CommandFailed(
                            cswStatus = cswOutcome.status,
                            sense = sense,
                            reason = "CSW=0x01${sense?.let { " (${it.formatHex()})" } ?: ""}"
                        )
                    }
                    else -> {
                        AppLogger.e(TAG, "Unexpected CSW status=${cswOutcome.status}")
                        recoverBotAndClearUnitAttention()
                        RawTocTransferOutcome.TransportError("Unexpected CSW status=${cswOutcome.status}", needsReset = true)
                    }
                }
            }
        }
    }

    private fun isInlineCsw(buffer: ByteArray, bytesRead: Int, expectedTag: Int): Boolean {
        if (bytesRead != 13 || buffer.size < 13) return false
        val bb = ByteBuffer.wrap(buffer, 0, 13).order(ByteOrder.LITTLE_ENDIAN)
        return bb.getInt(0) == CSW_SIGNATURE && bb.getInt(4) == expectedTag
    }

    private fun handleInlineCsw(status: Byte, failureLabel: String): RawTocTransferOutcome {
        AppLogger.w(TAG, "$failureLabel: status=0x${status.toString(16)}")
        return when (status) {
            CSW_STATUS_FAILED -> {
                val sense = queryRequestSense()
                RawTocTransferOutcome.CommandFailed(
                    cswStatus = status,
                    sense = sense,
                    reason = "CSW=0x01 (inline)${sense?.let { " (${it.formatHex()})" } ?: ""}"
                )
            }
            CSW_STATUS_PHASE_ERROR -> {
                recoverBotAndClearUnitAttention()
                RawTocTransferOutcome.TransportError("BOT Phase Error (0x02, inline)", needsReset = true)
            }
            else -> {
                recoverBotAndClearUnitAttention()
                RawTocTransferOutcome.TransportError("$failureLabel (CSW status=$status)", needsReset = true)
            }
        }
    }

    private fun handleFailedDataPhaseCsw(tag: Int, failureLabel: String): RawTocTransferOutcome {
        return when (val cswOutcome = readAndValidateCsw(tag)) {
            is CswOutcome.NeedsReset -> {
                recoverBotAndClearUnitAttention()
                RawTocTransferOutcome.TransportError("$failureLabel; ${cswOutcome.reason}", needsReset = true)
            }
            is CswOutcome.Valid -> {
                if (cswOutcome.status == CSW_STATUS_FAILED) {
                    val sense = queryRequestSense()
                    RawTocTransferOutcome.CommandFailed(
                        cswStatus = cswOutcome.status,
                        sense = sense,
                        reason = "$failureLabel, CSW=0x01${sense?.let { " (${it.formatHex()})" } ?: ""}"
                    )
                } else {
                    recoverBotAndClearUnitAttention()
                    RawTocTransferOutcome.TransportError("$failureLabel (CSW status=${cswOutcome.status})", needsReset = true)
                }
            }
        }
    }

    private fun readAndValidateCsw(expectedTag: Int): CswOutcome {
        val csw = ByteArray(13)
        var totalRead = transport.transferIn(inEndpoint, csw, csw.size, USB_TIMEOUT_MS)
        if (totalRead < 0) {
            AppLogger.w(TAG, "CSW transfer stalled ($totalRead); clearing Bulk-In halt and retrying CSW")
            val haltCleared = transport.clearStallAfterTransferFailure(inEndpoint, isIn = true)
            if (!haltCleared) {
                return CswOutcome.NeedsReset("CSW Bulk-In stall clear failed")
            }
            totalRead = transport.transferIn(inEndpoint, csw, csw.size, USB_TIMEOUT_MS)
            if (totalRead < 0) {
                transport.clearStallAfterTransferFailure(inEndpoint, isIn = true)
                AppLogger.e(TAG, "Failed to read CSW on retry ($totalRead)")
                return CswOutcome.NeedsReset("CSW read failed after stall clear ($totalRead)")
            }
        }
        while (totalRead in 1 until 13) {
            val chunk = transport.transferIn(inEndpoint, csw, totalRead, 13 - totalRead, USB_TIMEOUT_MS)
            if (chunk <= 0) break
            totalRead += chunk
        }
        if (totalRead < 13) {
            AppLogger.e(TAG, "Failed to read CSW: only $totalRead bytes received")
            return CswOutcome.NeedsReset("Short CSW ($totalRead bytes)")
        }

        val cswBuffer = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN)
        val cswSignature = cswBuffer.getInt(0)
        if (cswSignature != CSW_SIGNATURE) {
            AppLogger.e(TAG, "Invalid CSW signature")
            return CswOutcome.NeedsReset("Invalid CSW signature 0x${cswSignature.toString(16)}")
        }
        val cswTag = cswBuffer.getInt(4)
        if (cswTag != expectedTag) {
            AppLogger.e(TAG, "CSW tag mismatch: expected $expectedTag, got $cswTag")
            return CswOutcome.NeedsReset("CSW tag mismatch ($cswTag != $expectedTag)")
        }
        val residue = cswBuffer.getInt(8)
        val status = csw[12]
        if (status == CSW_STATUS_PHASE_ERROR) {
            AppLogger.e(TAG, "CSW indicates BOT Phase Error (0x02), residue=$residue")
            return CswOutcome.NeedsReset("BOT Phase Error (0x02)")
        }
        return CswOutcome.Valid(status, residue)
    }

    private fun queryRequestSense(): SenseInfo? {
        val tag = transport.nextTag()
        val cbw = ByteArray(31)
        val buffer = ByteBuffer.wrap(cbw).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(CBW_SIGNATURE)
        buffer.putInt(tag)
        buffer.putInt(18)
        buffer.put(0x80.toByte())
        buffer.put(0)
        buffer.put(6)

        buffer.put(0x03) // Opcode: REQUEST SENSE
        buffer.put(0)
        buffer.put(0)
        buffer.put(0)
        buffer.put(18)
        buffer.put(0)

        if (transport.transferOut(outEndpoint, cbw, cbw.size, USB_TIMEOUT_MS) < 0) {
            transport.clearStallAfterTransferFailure(outEndpoint, isIn = false)
            return null
        }

        val senseData = ByteArray(18)
        var dataRead = transport.transferIn(inEndpoint, senseData, senseData.size, USB_TIMEOUT_MS)
        if (dataRead < 0) {
            if (!transport.clearStallAfterTransferFailure(inEndpoint, isIn = true)) return null
            dataRead = transport.transferIn(inEndpoint, senseData, senseData.size, USB_TIMEOUT_MS)
        }

        val cswOutcome = readAndValidateCsw(tag)
        if (dataRead < 14 || cswOutcome !is CswOutcome.Valid || cswOutcome.status != CSW_STATUS_SUCCESS) {
            return null
        }

        val senseKey = senseData[2].toInt() and 0x0F
        val asc = senseData[12].toInt() and 0xFF
        val ascq = senseData[13].toInt() and 0xFF
        val info = SenseInfo(senseKey, asc, ascq)
        AppLogger.w(TAG, "READ TOC REQUEST SENSE: ${info.formatHex()}")
        UsbDebugLogger.log("READ TOC SENSE: ${info.formatHex()}")
        return info
    }

    private fun recoverBotAndClearUnitAttention() {
        val resetOk = transport.resetRecovery()
        AppLogger.w(TAG, "READ TOC BOT resetRecovery ok=$resetOk")
        UsbDebugLogger.log("READ TOC BOT resetRecovery ok=$resetOk")
        if (resetOk) {
            queryRequestSense()
        }
    }

    private fun parseStandardToc(tocData: ByteArray, totalTocRead: Int, msf: Boolean): ParseResult {
        val tocLength = ((tocData[0].toInt() and 0xFF) shl 8) or (tocData[1].toInt() and 0xFF)

        if (tocLength < 2) {
            AppLogger.e(TAG, "Invalid TOC length: $tocLength")
            return ParseResult.IncompleteOrTruncated("Invalid TOC length ($tocLength)")
        }

        if ((tocLength - 2) % 8 != 0) {
            AppLogger.e(TAG, "TOC descriptor alignment invalid")
            return ParseResult.ValidationError("TOC descriptor alignment invalid (tocLength=$tocLength)")
        }

        if (tocLength + 2 > totalTocRead) {
            AppLogger.e(TAG, "TOC length exceeds received bytes ($tocLength + 2 > $totalTocRead)")
            return ParseResult.IncompleteOrTruncated("TOC length ${tocLength + 2} > read $totalTocRead")
        }

        AppLogger.d(TAG, "TOC Claimed Length: $tocLength, Actual Bytes Read: $totalTocRead")

        data class RawTocEntry(val trackNumber: Int, val lba: Int, val ctrl: Int)
        val allEntries = mutableListOf<RawTocEntry>()
        var leadOutLba: Int? = null

        var offset = 4
        while (offset + 8 <= totalTocRead && offset < tocLength + 2) {
            val control = tocData[offset + 1].toInt() and 0x0F
            val trackNumber = tocData[offset + 2].toInt() and 0xFF
            val lba = if (msf) {
                // MMC-6 Format 0x00 MSF descriptor: bytes +4=0x00, +5=M, +6=S, +7=F
                val min = tocData[offset + 5].toInt() and 0xFF
                val sec = tocData[offset + 6].toInt() and 0xFF
                val frame = tocData[offset + 7].toInt() and 0xFF
                if (sec >= 60 || frame >= 75) {
                    AppLogger.e(TAG, "Invalid MSF values in TOC track=$trackNumber: $min:$sec:$frame")
                    return ParseResult.ValidationError("Invalid MSF ($min:$sec:$frame) for track $trackNumber")
                }
                ((min * 60) + sec) * 75 + frame
            } else {
                ((tocData[offset + 4].toInt() and 0xFF) shl 24) or
                    ((tocData[offset + 5].toInt() and 0xFF) shl 16) or
                    ((tocData[offset + 6].toInt() and 0xFF) shl 8) or
                    (tocData[offset + 7].toInt() and 0xFF)
            }

            AppLogger.d(TAG, "TOC track=$trackNumber lba=$lba ctrl=$control")

            if (trackNumber == 0xAA) {
                leadOutLba = lba
            } else {
                allEntries.add(RawTocEntry(trackNumber, lba, control))
            }

            offset += 8
        }

        val isDataTrack: (Int) -> Boolean = { ctrl -> (ctrl and 0x04) != 0 }
        val lastAudioTrackIndex = allEntries.indexOfLast { !isDataTrack(it.ctrl) }
        val isCdExtra = lastAudioTrackIndex in 0 until allEntries.size - 1 && isDataTrack(allEntries.last().ctrl)

        val audioEntries = if (lastAudioTrackIndex >= 0) {
            allEntries.take(lastAudioTrackIndex + 1).map { TocEntry(it.trackNumber, it.lba) }
        } else {
            emptyList()
        }

        AppLogger.d(TAG, "Audio track count=${audioEntries.size}")
        if (audioEntries.isNotEmpty()) {
            AppLogger.d(TAG, "Last audio track=${audioEntries.last().trackNumber}")
        }

        // Normalise to 150-based LBAs (Redbook standard).
        // Some drives (e.g. ASUS SDRW-08D2S-U) return 0-based LBAs with track 1 at LBA 0.
        // MusicBrainz, AccurateRip, and the ripping pipeline all expect 150-based offsets.
        AppLogger.d(TAG, "Track1 raw=${audioEntries.firstOrNull()?.lba}")
        val pregapOffset = if (audioEntries.firstOrNull()?.lba == 0) 150 else 0
        AppLogger.d(TAG, "Pregap adjustment=$pregapOffset")
        val normalisedEntries = if (pregapOffset == 0) audioEntries else audioEntries.map { it.copy(lba = it.lba + pregapOffset) }
        val normalisedLeadOut = leadOutLba?.let { it + pregapOffset }

        var audioLeadOutLba: Int? = null
        var audioLeadOutSource: AudioLeadOutSource? = null
        var firstDataTrackLba: Int? = null

        val hasDataTrack = allEntries.any { isDataTrack(it.ctrl) }
        val firstDataTrackIndex = allEntries.indexOfFirst { isDataTrack(it.ctrl) }

        if (hasDataTrack && isCdExtra) {
            val lastAudioLba = normalisedEntries.lastOrNull()?.lba

            AppLogger.d(TAG, "Raw physical leadout=$leadOutLba")
            AppLogger.d(TAG, "Normalised physical leadout=$normalisedLeadOut")

            // Tier 1: Full TOC A2
            var candidateLeadout = fetchAudioLeadOutFromFullToc(lastAudioLba, normalisedLeadOut, pregapOffset)
            var valid = candidateLeadout != null &&
                (lastAudioLba == null || candidateLeadout > lastAudioLba) &&
                (normalisedLeadOut == null || candidateLeadout < normalisedLeadOut)

            if (valid) {
                audioLeadOutLba = candidateLeadout
                audioLeadOutSource = AudioLeadOutSource.FULL_TOC_A2
                AppLogger.d(TAG, "Selected MB leadout source=full_toc_a2")
            } else {
                if (candidateLeadout != null) {
                    AppLogger.d(TAG, "Full TOC A2 returned invalid leadout ($candidateLeadout); falling back to MSF session read")
                } else {
                    AppLogger.d(TAG, "Full TOC A2 lookup failed; falling back to MSF session read")
                }

                // Tier 2: MSF Session 1
                candidateLeadout = fetchAudioLeadOutFromMsfSession1(lastAudioLba, normalisedLeadOut, pregapOffset)
                if (candidateLeadout != null) {
                    audioLeadOutLba = candidateLeadout
                    audioLeadOutSource = AudioLeadOutSource.SESSION1_MSF
                    AppLogger.d(TAG, "Selected MB leadout source=msf_session1")
                } else {
                    AppLogger.d(TAG, "MSF session read failed; falling back to heuristic")

                    // Tier 3: Heuristic
                    val isPureCdExtra = firstDataTrackIndex > 0 &&
                        firstDataTrackIndex == allEntries.indexOfLast { !isDataTrack(it.ctrl) } + 1

                    if (isPureCdExtra) {
                        val firstDataTrackLbaNormalised = allEntries[firstDataTrackIndex].lba + pregapOffset
                        firstDataTrackLba = firstDataTrackLbaNormalised
                        val heuristicLeadout = firstDataTrackLbaNormalised - 11400

                        val heuristicValid = (lastAudioLba == null || heuristicLeadout > lastAudioLba) &&
                            (normalisedLeadOut == null || heuristicLeadout < normalisedLeadOut)

                        if (heuristicValid) {
                            AppLogger.w(TAG, "Drive does not support Full TOC; using heuristic CD-Extra leadout fallback")
                            AppLogger.w(TAG, "firstDataTrackLba=$firstDataTrackLbaNormalised heuristicLeadout=$heuristicLeadout")
                            AppLogger.w(TAG, "MusicBrainz ID may be incorrect for discs with non-standard session pregaps")
                            audioLeadOutLba = heuristicLeadout
                            audioLeadOutSource = AudioLeadOutSource.HEURISTIC
                            AppLogger.d(TAG, "Selected MB leadout source=heuristic_pregap")
                        } else {
                            firstDataTrackLba = null
                            AppLogger.d(TAG, "Heuristic rejected by validation; using physical leadout")
                        }
                    } else {
                        AppLogger.d(TAG, "Structural validation failed for heuristic; using physical leadout")
                    }
                }
            }

            if (audioLeadOutLba == null) {
                AppLogger.d(TAG, "Selected MB leadout source=physical_leadout")
            }
        } else {
            if (hasDataTrack && !isCdExtra) {
                AppLogger.d(TAG, "Disc has data tracks but is not a standard CD-Extra; using physical leadout")
            } else {
                AppLogger.d(TAG, "Single-session audio CD; using physical leadout")
            }
            AppLogger.d(TAG, "Selected MB leadout source=physical_leadout")
        }

        if (normalisedLeadOut == null) {
            AppLogger.e(TAG, "Missing physical leadout")
            return ParseResult.ValidationError("Missing physical leadout")
        }
        AppLogger.d(TAG, "Final MB leadout=${audioLeadOutLba ?: normalisedLeadOut}")

        for (i in 1 until allEntries.size) {
            if (allEntries[i].lba <= allEntries[i - 1].lba) {
                AppLogger.e(TAG, "Non-monotonic track LBA")
                return ParseResult.ValidationError("Non-monotonic track LBA")
            }
        }

        if (audioEntries.isNotEmpty() && leadOutLba!! <= audioEntries.last().lba) {
            AppLogger.e(TAG, "Invalid leadout ordering against audio tracks")
            return ParseResult.ValidationError("Invalid leadout ordering against audio tracks")
        }

        val trackSet = mutableSetOf<Int>()
        for (entry in allEntries) {
            if (!trackSet.add(entry.trackNumber)) {
                AppLogger.e(TAG, "Duplicate track number: ${entry.trackNumber}")
                return ParseResult.ValidationError("Duplicate track number: ${entry.trackNumber}")
            }
        }

        val normalisedAudioLeadOut = audioLeadOutLba

        val pair = Pair(
            DiscToc(normalisedEntries, normalisedLeadOut, pregapOffset, normalisedAudioLeadOut, audioLeadOutSource, firstDataTrackLba),
            tocData.copyOf(totalTocRead)
        )
        AppLogger.d(TAG, "Generated MB Disc ID: ${com.bitperfect.core.utils.computeMusicBrainzDiscId(pair.first)}")
        return ParseResult.Valid(pair)
    }

    private fun fetchAudioLeadOutFromFullToc(lastAudioTrackLba: Int?, physicalLeadOutLba: Int?, pregapOffset: Int): Int? {
        AppLogger.d(TAG, "Fetching Full TOC (Format=0x02) to determine audio session leadout")
        val tag = transport.nextTag()
        val allocLen = 2048
        val cbw = buildReadTocCbw(
            tag = tag,
            allocLen = allocLen,
            msf = true,
            format = 2,
            session = 0,
            cbLength = 10
        )

        val transferred = transport.transferOut(outEndpoint, cbw, cbw.size, USB_TIMEOUT_MS)
        if (transferred < 0) {
            transport.clearStallAfterTransferFailure(outEndpoint, isIn = false)
            AppLogger.e(TAG, "Failed to send CBW for Full TOC")
            return null
        }

        val tocData = ByteArray(allocLen)
        val totalTocRead = transport.transferInFully(inEndpoint, tocData, allocLen, USB_TIMEOUT_MS)
        if (isInlineCsw(tocData, totalTocRead, tag)) {
            val inlineStatus = tocData[12]
            AppLogger.w(TAG, "Full TOC returned inline CSW status=0x${inlineStatus.toString(16)}")
            if (inlineStatus == CSW_STATUS_FAILED) {
                queryRequestSense()
            } else {
                recoverBotAndClearUnitAttention()
            }
            return null
        }
        if (totalTocRead < 4) {
            if (totalTocRead < 0) {
                transport.clearStallAfterTransferFailure(inEndpoint, isIn = true)
            }
            AppLogger.e(TAG, "Failed to read Full TOC data")
            val cswDrain = readAndValidateCsw(tag)
            if (cswDrain is CswOutcome.NeedsReset) {
                recoverBotAndClearUnitAttention()
            } else if (cswDrain is CswOutcome.Valid && cswDrain.status == CSW_STATUS_FAILED) {
                queryRequestSense()
            }
            return null
        }

        val cswOutcome = readAndValidateCsw(tag)
        when (cswOutcome) {
            is CswOutcome.NeedsReset -> {
                AppLogger.e(TAG, "Invalid or failed CSW for Full TOC: ${cswOutcome.reason}")
                recoverBotAndClearUnitAttention()
                return null
            }
            is CswOutcome.Valid -> {
                AppLogger.d(TAG, "Full TOC CSW residue=${cswOutcome.residue}")
                if (cswOutcome.status != CSW_STATUS_SUCCESS) {
                    AppLogger.e(TAG, "Full TOC failed CSW status=${cswOutcome.status}")
                    if (cswOutcome.status == CSW_STATUS_FAILED) {
                        queryRequestSense()
                    }
                    return null
                }
            }
        }

        val tocLength = ((tocData[0].toInt() and 0xFF) shl 8) or (tocData[1].toInt() and 0xFF)

        if (tocLength < 2) {
            AppLogger.e(TAG, "Invalid Full TOC length")
            return null
        }

        if (tocLength + 2 > totalTocRead) {
            AppLogger.e(TAG, "Full TOC length exceeds received bytes")
            return null
        }

        val descriptorBytes = minOf(tocLength - 2, totalTocRead - 4)
        var offset = 4
        val audioSessions = mutableSetOf<Int>()

        // Scan Full TOC descriptors to identify audio sessions
        while (offset + 10 < totalTocRead && offset + 10 < 4 + descriptorBytes) {
            val session = tocData[offset].toInt() and 0xFF
            val control = tocData[offset + 1].toInt() and 0x0F
            val point = tocData[offset + 3].toInt() and 0xFF

            if (point in 0x01..0x63) {
                val isData = (control and 0x04) != 0
                if (!isData) {
                    audioSessions.add(session)
                }
            }
            offset += 11
        }

        if (audioSessions.isEmpty()) {
            AppLogger.e(TAG, "No audio sessions found in Full TOC")
            return null
        }
        val targetSession = audioSessions.maxOrNull()!!
        AppLogger.d(TAG, "Identified audio sessions: $audioSessions. Selected target session=$targetSession")

        offset = 4
        while (offset + 10 < totalTocRead && offset + 10 < 4 + descriptorBytes) {
            val session = tocData[offset].toInt() and 0xFF
            val point = tocData[offset + 3].toInt() and 0xFF

            if (session == targetSession && point == 0xA2) {
                val pmin = tocData[offset + 8].toInt() and 0xFF
                val psec = tocData[offset + 9].toInt() and 0xFF
                val pframe = tocData[offset + 10].toInt() and 0xFF

                val lba = ((pmin * 60) + psec) * 75 + pframe
                val normalisedLba = lba + pregapOffset
                AppLogger.d(TAG, "Session $targetSession A2 leadout MSF=$pmin:$psec:$pframe lba=$normalisedLba")

                if (lastAudioTrackLba != null && normalisedLba <= lastAudioTrackLba) {
                    AppLogger.w(TAG, "Extracted Full TOC A2 leadout ($normalisedLba) <= last audio track LBA ($lastAudioTrackLba)")
                    return null
                }
                if (physicalLeadOutLba != null && normalisedLba >= physicalLeadOutLba) {
                    AppLogger.w(TAG, "Extracted Full TOC A2 leadout ($normalisedLba) >= physical leadout ($physicalLeadOutLba)")
                    return null
                }

                return normalisedLba
            }

            offset += 11
        }

        AppLogger.e(TAG, "Failed to find 0xA2 entry for target session $targetSession in Full TOC")
        return null
    }

    private fun fetchAudioLeadOutFromMsfSession1(lastAudioTrackLba: Int?, physicalLeadOutLba: Int?, pregapOffset: Int): Int? {
        AppLogger.d(TAG, "Fetching MSF Session 1 (Format=0x00) to determine audio session leadout")
        val tag = transport.nextTag()
        val allocLen = 2048
        val cbw = buildReadTocCbw(
            tag = tag,
            allocLen = allocLen,
            msf = true,
            format = 0x00,
            session = 1,
            cbLength = 10
        )

        val transferred = transport.transferOut(outEndpoint, cbw, cbw.size, USB_TIMEOUT_MS)
        if (transferred < 0) {
            transport.clearStallAfterTransferFailure(outEndpoint, isIn = false)
            AppLogger.e(TAG, "Failed to send CBW for MSF Session 1")
            return null
        }

        val tocData = ByteArray(allocLen)
        val totalBytesRead = transport.transferInFully(inEndpoint, tocData, allocLen, USB_TIMEOUT_MS)
        if (isInlineCsw(tocData, totalBytesRead, tag)) {
            val inlineStatus = tocData[12]
            AppLogger.w(TAG, "MSF Session 1 returned inline CSW status=0x${inlineStatus.toString(16)}")
            if (inlineStatus == CSW_STATUS_FAILED) {
                queryRequestSense()
            } else {
                recoverBotAndClearUnitAttention()
            }
            return null
        }
        if (totalBytesRead < 4) {
            if (totalBytesRead < 0) {
                transport.clearStallAfterTransferFailure(inEndpoint, isIn = true)
            }
            AppLogger.e(TAG, "Failed to read MSF Session 1 data")
            val cswDrain = readAndValidateCsw(tag)
            if (cswDrain is CswOutcome.NeedsReset) {
                recoverBotAndClearUnitAttention()
            } else if (cswDrain is CswOutcome.Valid && cswDrain.status == CSW_STATUS_FAILED) {
                queryRequestSense()
            }
            return null
        }

        val cswOutcome = readAndValidateCsw(tag)
        when (cswOutcome) {
            is CswOutcome.NeedsReset -> {
                AppLogger.e(TAG, "Invalid or failed CSW for MSF Session 1: ${cswOutcome.reason}")
                recoverBotAndClearUnitAttention()
                return null
            }
            is CswOutcome.Valid -> {
                AppLogger.d(TAG, "MSF Session 1 CSW residue=${cswOutcome.residue}")
                if (cswOutcome.status != CSW_STATUS_SUCCESS) {
                    AppLogger.e(TAG, "MSF Session 1 failed CSW status=${cswOutcome.status}")
                    if (cswOutcome.status == CSW_STATUS_FAILED) {
                        queryRequestSense()
                    }
                    return null
                }
            }
        }

        val tocLength = ((tocData[0].toInt() and 0xFF) shl 8) or (tocData[1].toInt() and 0xFF)
        if (tocLength + 2 > totalBytesRead) {
            AppLogger.e(TAG, "MSF Session 1 TOC length exceeds received bytes")
            return null
        }

        var offset = 4
        // Scan standard TOC descriptors (8 bytes each) to find 0xAA leadout for Session 1
        while (offset + 7 < totalBytesRead && offset < tocLength + 2) {
            val trackNumber = tocData[offset + 2].toInt() and 0xFF
            // MMC-6 Format 0x00 MSF descriptor: bytes +4=0x00, +5=M, +6=S, +7=F
            val min = tocData[offset + 5].toInt() and 0xFF
            val sec = tocData[offset + 6].toInt() and 0xFF
            val frame = tocData[offset + 7].toInt() and 0xFF

            if (trackNumber == 0xAA) {
                // Skip impossible MSF values
                if (sec >= 60 || frame >= 75) {
                    offset += 8
                    continue
                }

                val lba = ((min * 60) + sec) * 75 + frame
                val normalisedLba = lba + pregapOffset
                AppLogger.d(TAG, "MSF TOC session-1 leadout: MSF=$min:$sec:$frame lba=$normalisedLba")

                if (lastAudioTrackLba != null && normalisedLba <= lastAudioTrackLba) {
                    AppLogger.w(TAG, "MSF session-1 leadout ($normalisedLba) <= last audio track LBA ($lastAudioTrackLba)")
                    return null
                }
                if (physicalLeadOutLba != null && normalisedLba >= physicalLeadOutLba) {
                    AppLogger.w(TAG, "MSF session-1 leadout ($normalisedLba) >= physical leadout ($physicalLeadOutLba)")
                    return null
                }

                return normalisedLba
            }

            // Skip malformed descriptor tails
            if (trackNumber == 0x00) {
                offset += 8
                continue
            }

            offset += 8
        }

        AppLogger.e(TAG, "Failed to find valid 0xAA entry in MSF Session 1")
        return null
    }

    companion object {
        private const val TAG = "ReadTocCommand"
        private const val USB_TIMEOUT_MS = 5000
        private const val STANDARD_TOC_MAX_BYTES = 804
        private const val USB_SUBCLASS_ATAPI = 2
        private const val CBW_SIGNATURE = 0x43425355 // "USBC"
        private const val CSW_SIGNATURE = 0x53425355 // "USBS"
        private const val CSW_STATUS_SUCCESS: Byte = 0x00
        private const val CSW_STATUS_FAILED: Byte = 0x01
        private const val CSW_STATUS_PHASE_ERROR: Byte = 0x02
    }
}
