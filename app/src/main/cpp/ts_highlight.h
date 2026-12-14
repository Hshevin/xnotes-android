#pragma once
#include <regex.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include "tree_sitter/api.h"

// --- query predicate evaluation ---
// ts_query returns #eq?/#match?-style predicates for the CALLER to check; without
// this, constrained captures over-apply (every identifier lights up as a constant).
// Supported: eq?, not-eq?, any-of?, not-any-of?, match?, not-match? (POSIX ERE).
// Unknown predicates and directives (#set! etc.) pass, so exotic queries degrade
// to over-highlighting instead of dropping out.

static bool match_capture_text(const TSQueryMatch *m, uint32_t value_id,
                               const char *text, const char **out, uint32_t *out_len) {
    for (uint16_t i = 0; i < m->capture_count; i++) {
        if (m->captures[i].index == value_id) {
            TSNode node = m->captures[i].node;
            uint32_t start = ts_node_start_byte(node);
            *out = text + start;
            *out_len = ts_node_end_byte(node) - start;
            return true;
        }
    }
    return false;
}

static bool regex_matches(const char *pattern, uint32_t plen, const char *s, uint32_t slen) {
    char *pat = malloc(plen + 1);
    char *str = malloc(slen + 1);
    bool result = false;
    if (pat && str) {
        memcpy(pat, pattern, plen);
        pat[plen] = 0;
        memcpy(str, s, slen);
        str[slen] = 0;
        regex_t re;
        if (regcomp(&re, pat, REG_EXTENDED | REG_NOSUB) == 0) {
            result = regexec(&re, str, 0, NULL, 0) == 0;
            regfree(&re);
        }
    }
    free(pat);
    free(str);
    return result;
}

static bool pattern_predicates_pass(const TSQuery *query, const TSQueryMatch *m, const char *text) {
    uint32_t step_count;
    const TSQueryPredicateStep *steps =
        ts_query_predicates_for_pattern(query, m->pattern_index, &step_count);
    uint32_t i = 0;
    while (i < step_count) {
        // One predicate runs from here to the next Done step.
        uint32_t end = i;
        while (end < step_count && steps[end].type != TSQueryPredicateStepTypeDone) end++;
        if (steps[i].type == TSQueryPredicateStepTypeString && end > i) {
            uint32_t name_len;
            const char *name = ts_query_string_value_for_id(query, steps[i].value_id, &name_len);
            bool negate = name_len >= 4 && strncmp(name, "not-", 4) == 0;
            const char *op = negate ? name + 4 : name;
            uint32_t op_len = negate ? name_len - 4 : name_len;
            bool known = false;
            bool pass = true;
            const char *cap_text = NULL;
            uint32_t cap_len = 0;
            bool have_cap = end > i + 1 &&
                steps[i + 1].type == TSQueryPredicateStepTypeCapture &&
                match_capture_text(m, steps[i + 1].value_id, text, &cap_text, &cap_len);

            if (op_len == 3 && strncmp(op, "eq?", 3) == 0 && have_cap && end > i + 2) {
                known = true;
                if (steps[i + 2].type == TSQueryPredicateStepTypeString) {
                    uint32_t vlen;
                    const char *v = ts_query_string_value_for_id(query, steps[i + 2].value_id, &vlen);
                    pass = cap_len == vlen && strncmp(cap_text, v, vlen) == 0;
                } else {
                    const char *other = NULL;
                    uint32_t other_len = 0;
                    pass = match_capture_text(m, steps[i + 2].value_id, text, &other, &other_len) &&
                        cap_len == other_len && strncmp(cap_text, other, cap_len) == 0;
                }
            } else if (op_len == 6 && strncmp(op, "match?", 6) == 0 && have_cap && end > i + 2 &&
                       steps[i + 2].type == TSQueryPredicateStepTypeString) {
                known = true;
                uint32_t plen;
                const char *pat = ts_query_string_value_for_id(query, steps[i + 2].value_id, &plen);
                pass = regex_matches(pat, plen, cap_text, cap_len);
            } else if (op_len == 7 && strncmp(op, "any-of?", 7) == 0 && have_cap) {
                known = true;
                pass = false;
                for (uint32_t a = i + 2; a < end; a++) {
                    if (steps[a].type != TSQueryPredicateStepTypeString) continue;
                    uint32_t vlen;
                    const char *v = ts_query_string_value_for_id(query, steps[a].value_id, &vlen);
                    if (cap_len == vlen && strncmp(cap_text, v, vlen) == 0) {
                        pass = true;
                        break;
                    }
                }
            }
            if (known) {
                if (negate) pass = !pass;
                if (!pass) return false;
            }
        }
        i = end + 1;
    }
    return true;
}

// Preserve match and capture order, including nested spans. FlowLayout resolves overlaps.
// The caller owns the returned buffer, even for a successful query with zero captures.
static int32_t *highlight_captures(const TSLanguage *lang, const TSQuery *query,
                                   const char *text, uint32_t length, int *count) {
    TSParser *parser = ts_parser_new();
    if (!parser) return NULL;
    TSTree *tree = ts_parser_set_language(parser, lang)
        ? ts_parser_parse_string(parser, NULL, text, length) : NULL;
    ts_parser_delete(parser);
    if (!tree) return NULL;
    TSQueryCursor *cursor = ts_query_cursor_new();
    size_t capacity = 256, n = 0;
    int32_t *buf = cursor ? malloc(capacity * 3 * sizeof(*buf)) : NULL;
    if (cursor) ts_query_cursor_exec(cursor, query, ts_tree_root_node(tree));
    TSQueryMatch match;
    while (buf && ts_query_cursor_next_match(cursor, &match)) {
        if (!pattern_predicates_pass(query, &match, text)) continue;
        for (uint16_t i = 0; i < match.capture_count; i++) {
            if (n == capacity) {
                capacity *= 2;
                int32_t *grown = capacity <= INT32_MAX / 3 && capacity <= SIZE_MAX / 3 / sizeof(*buf)
                    ? realloc(buf, capacity * 3 * sizeof(*buf)) : NULL;
                if (!grown) { free(buf); buf = NULL; break; }
                buf = grown;
            }
            TSNode node = match.captures[i].node;
            buf[n * 3] = (int32_t)ts_node_start_byte(node);
            buf[n * 3 + 1] = (int32_t)ts_node_end_byte(node);
            buf[n * 3 + 2] = (int32_t)match.captures[i].index;
            n++;
        }
    }
    if (cursor) ts_query_cursor_delete(cursor);
    ts_tree_delete(tree);
    *count = (int)(n * 3);
    return buf;
}
