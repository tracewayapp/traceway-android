package com.tracewayapp.traceway.internal

import java.io.PrintWriter
import java.io.Writer

/**
 * Formats a Throwable similarly to the Flutter SDK's `formatException`:
 * first line is `<ErrorType>: <message>`, followed by stack frames.
 *
 * Java's default stack trace printer already produces a layout the
 * Traceway backend's stack-frame parser handles, so we delegate to
 * [Throwable.printStackTrace] for the body.
 *
 * The text is bounded ([MAX_STACKTRACE_HEAD_CHARS] and
 * [MAX_STACKTRACE_TAIL_CHARS]): a `StackOverflowError` has tens of
 * thousands of frames, megabytes that no record could carry. Of a longer
 * trace the first lines and the last lines are kept, each whole (a frame
 * is a line, and the server reads them line by line), with one line
 * between them that says how many were left out.
 */
internal fun formatException(error: Throwable): String {
    val out = BoundedLines()
    out.append(error.javaClass.name)
    val msg = error.localizedMessage
    if (!msg.isNullOrEmpty()) {
        out.append(": ")
        out.append(msg)
    }
    out.append("\n")

    // The printer's own first line (the throwable's toString) is replaced by the one above.
    val frames = SkipFirstLine(out)
    val printer = PrintWriter(frames)
    error.printStackTrace(printer)
    printer.flush()

    return out.toString().trimEnd()
}

/** The most the top of a formatted stack trace takes, and the most its end takes, in characters. */
internal const val MAX_STACKTRACE_HEAD_CHARS = 64 * 1024
internal const val MAX_STACKTRACE_TAIL_CHARS = 24 * 1024

/** One line of a trace is cut here: a message of megabytes is not a frame. */
private const val MAX_LINE_CHARS = 8 * 1024

/**
 * Text taken line by line, of which the first [MAX_STACKTRACE_HEAD_CHARS]
 * and the last [MAX_STACKTRACE_TAIL_CHARS] are kept, in whole lines; it
 * never holds more than that, however much is written.
 */
private class BoundedLines : Writer() {
    private val head = StringBuilder()
    private val tail = java.util.ArrayDeque<String>()
    private val line = StringBuilder()
    private var headFull = false
    private var tailChars = 0
    private var leftOut = 0L

    override fun write(buffer: CharArray, offset: Int, length: Int) {
        for (i in offset until offset + length) {
            val c = buffer[i]
            if (c == '\n') {
                endLine()
            } else if (line.length < MAX_LINE_CHARS) {
                line.append(c)
            }
        }
    }

    private fun endLine() {
        val text = line.toString()
        line.setLength(0)
        if (!headFull && head.length + text.length + 1 <= MAX_STACKTRACE_HEAD_CHARS) {
            head.append(text).append('\n')
            return
        }
        headFull = true
        tail.addLast(text)
        tailChars += text.length + 1
        while (tailChars > MAX_STACKTRACE_TAIL_CHARS && tail.size > 1) {
            tailChars -= tail.removeFirst().length + 1
            leftOut++
        }
    }

    override fun flush() {}

    override fun close() {}

    override fun toString(): String {
        if (line.isNotEmpty()) endLine()
        if (tail.isEmpty()) return head.toString()
        val out = StringBuilder(head.length + tailChars + 48)
        out.append(head)
        if (leftOut > 0) out.append("\t... ").append(leftOut).append(" frames left out ...\n")
        for (text in tail) out.append(text).append('\n')
        return out.toString()
    }
}

/** Passes on what is written after the first line break. */
private class SkipFirstLine(private val out: Writer) : Writer() {
    private var skipping = true

    override fun write(buffer: CharArray, offset: Int, length: Int) {
        var from = offset
        val end = offset + length
        if (skipping) {
            while (from < end && buffer[from] != '\n') from++
            if (from == end) return
            skipping = false
            from++
        }
        if (from < end) out.write(buffer, from, end - from)
    }

    override fun flush() {}

    override fun close() {}
}
