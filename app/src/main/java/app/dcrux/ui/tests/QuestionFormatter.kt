package app.dcrux.ui.tests

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** A structured piece of a parsed exam question. */
sealed interface QPart {
    data class Stem(val text: String) : QPart
    data class Labeled(val label: String, val text: String) : QPart
    data class Numbered(val marker: String, val text: String) : QPart
    data class Closing(val text: String) : QPart
}

/**
 * Turns merged paragraph exam questions (e.g. "Consider... 1. ... 2. ... Which of the above...?",
 * "Assertion (A): ... Reason (R): ...", "Statement-I: ... Statement-II: ...") into crisp,
 * structured exam-grade blocks. Works on both new AI output and older saved tests.
 */
object QuestionFormatter {
    private val OPT_PREFIX = Regex("""^\s*(?:\(?[A-Da-d1-4]\)|[A-Da-d][.)])\s+""")

    private val CLOSING_RE = Regex(
        """(?i)(?<!^)\s+(?=(?:Which of the (?:above|statements?|following|pairs?|options?)|How many of the (?:above|statements?|following|pairs?)|Select the correct (?:answer|option|code|statement|pair)|Choose the correct (?:answer|option|statement)|Which one of the following (?:is|are) correct|In the context of which|From the above|Based on the above)\b)"""
    )

    private val LABEL_RE = Regex(
        """(?i)(?:^|\s)((?:Assertion\s*\(A\)|Reason\s*\(R\)|Assertion|Reason|Statement[-\s]*(?:III|II|I|IV|1|2|3|4)|Pair\s*(?:III|II|I|IV|1|2|3|4)|List[-\s]*(?:II|I|1|2)|Column[-\s]*(?:II|I|1|2))\s*:)"""
    )

    private val NUM_SPLIT_RE = Regex("""(?:^|\s)(\d{1,2})\.\s+""")
    private val ROMAN_SPLIT_RE = Regex("""(?:^|\s)\((i{1,3}|iv|v|[a-d])\)\s+""", RegexOption.IGNORE_CASE)

    /** Removes accidental redundant prefixes like "A) " or "(a) " inside an option string. */
    fun cleanOption(option: String): String = option.replaceFirst(OPT_PREFIX, "").trim().ifEmpty { option.trim() }

    fun parse(raw: String): List<QPart> {
        val normalized = raw
            .replace("\r\n", "\n")
            .replace(Regex("[ \\t]+"), " ")
            .replace(Regex("\\n{2,}"), "\n")
            .trim()
        if (normalized.isEmpty()) return emptyList()

        // Step 1: separate the closing prompt line (e.g. "Which of the statements given above is/are correct?").
        val closingMatch = CLOSING_RE.findAll(normalized).lastOrNull()
        val body: String
        val closing: String?
        if (closingMatch != null && closingMatch.range.first > 12) {
            body = normalized.substring(0, closingMatch.range.first).trim()
            closing = normalized.substring(closingMatch.range.last + 1).trim()
        } else {
            body = normalized
            closing = null
        }

        val out = ArrayList<QPart>()

        // Step 2: check labeled blocks (Assertion / Reason / Statement-I / Statement-II / List-I / List-II).
        val labelMatches = LABEL_RE.findAll(body).toList()
        if (labelMatches.size >= 2) {
            val lead = body.substring(0, labelMatches.first().range.first).trim()
            if (lead.isNotEmpty()) out += QPart.Stem(lead)
            labelMatches.forEachIndexed { idx, m ->
                val label = m.groupValues[1].replace(Regex("\\s+"), " ").trim().removeSuffix(":").trim()
                val start = m.range.last + 1
                val end = if (idx + 1 < labelMatches.size) labelMatches[idx + 1].range.first else body.length
                val txt = body.substring(start, end).trim()
                if (txt.isNotEmpty()) out += QPart.Labeled(label, txt)
            }
            if (!closing.isNullOrBlank()) out += QPart.Closing(closing)
            return out
        }

        // Step 3: check inline or newline-separated numbered items ("1. ... 2. ... 3. ...").
        val numMatches = NUM_SPLIT_RE.findAll(body).toList()
            .filter { m ->
                val n = m.groupValues[1].toIntOrNull() ?: return@filter false
                // Guard against years/decimals like "2024. " or "3.14".
                n in 1..10
            }
        val sequentialNums = buildList {
            var expect = 1
            for (m in numMatches) {
                if (m.groupValues[1].toInt() == expect) { add(m); expect++ }
            }
        }
        if (sequentialNums.size >= 2) {
            val lead = body.substring(0, sequentialNums.first().range.first).trim()
            if (lead.isNotEmpty()) out += QPart.Stem(lead)
            sequentialNums.forEachIndexed { idx, m ->
                val start = m.range.last + 1
                val end = if (idx + 1 < sequentialNums.size) sequentialNums[idx + 1].range.first else body.length
                val txt = body.substring(start, end).trim().trimEnd('\n')
                if (txt.isNotEmpty()) out += QPart.Numbered(m.groupValues[1], txt)
            }
            if (!closing.isNullOrBlank()) out += QPart.Closing(closing)
            return out
        }

        // Step 4: check roman/lettered sub-items "(i) ... (ii) ..." or "(a) ... (b) ...".
        val subMatches = ROMAN_SPLIT_RE.findAll(body).toList()
        if (subMatches.size >= 2) {
            val lead = body.substring(0, subMatches.first().range.first).trim()
            if (lead.isNotEmpty()) out += QPart.Stem(lead)
            subMatches.forEachIndexed { idx, m ->
                val start = m.range.last + 1
                val end = if (idx + 1 < subMatches.size) subMatches[idx + 1].range.first else body.length
                val txt = body.substring(start, end).trim()
                if (txt.isNotEmpty()) out += QPart.Numbered(m.groupValues[1].lowercase(), txt)
            }
            if (!closing.isNullOrBlank()) out += QPart.Closing(closing)
            return out
        }

        // Step 5: preserve explicit line breaks as clean paragraphs.
        body.lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
            out += QPart.Stem(line)
        }
        if (!closing.isNullOrBlank()) out += QPart.Closing(closing)
        return out
    }

    /** Multi-line plain text version for PDF export so printed papers look crisp too. */
    fun formatPlain(raw: String): String = parse(raw).joinToString("\n") { part ->
        when (part) {
            is QPart.Stem -> part.text
            is QPart.Labeled -> "  ${part.label}: ${part.text}"
            is QPart.Numbered -> "  ${part.marker}.  ${part.text}"
            is QPart.Closing -> "\n${part.text}"
        }
    }.trim()
}

/** Crisp exam-grade renderer for Prelims & Mains questions (stems, statements, assertions, closing ask). */
@Composable
fun FormattedQuestion(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
) {
    val parts = remember(text) { QuestionFormatter.parse(text) }
    val cs = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        parts.forEach { part ->
            when (part) {
                is QPart.Stem -> Text(part.text, style = style, color = cs.onSurface)
                is QPart.Labeled -> Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(cs.surfaceContainerHigh)
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        part.label,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = cs.primary,
                    )
                    Text(part.text, style = MaterialTheme.typography.bodyMedium, color = cs.onSurface)
                }
                is QPart.Numbered -> Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(cs.surfaceContainerHigh.copy(alpha = 0.7f))
                        .padding(horizontal = 11.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Box(
                        Modifier
                            .padding(top = 1.dp)
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(cs.primaryContainer),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            part.marker,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = cs.onPrimaryContainer,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(part.text, style = MaterialTheme.typography.bodyMedium, color = cs.onSurface, modifier = Modifier.weight(1f))
                }
                is QPart.Closing -> Text(
                    part.text,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = cs.onSurface,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}
