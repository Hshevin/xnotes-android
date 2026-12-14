#include "xnotes_native.h"
#include "ts_highlight.h"

#define XNOTES_LANGUAGE(name, symbol) const TSLanguage *symbol(void);
#include "languages.inc"
#undef XNOTES_LANGUAGE

static const struct {
    const char *name;
    const TSLanguage *(*load)(void);
} languages[] = {
#define XNOTES_LANGUAGE(name, symbol) {name, symbol},
#include "languages.inc"
#undef XNOTES_LANGUAGE
};

int xn_ts_count(void) { return sizeof(languages) / sizeof(languages[0]); }

const char *xn_ts_name(int index) {
    return index >= 0 && index < xn_ts_count() ? languages[index].name : NULL;
}

char *xn_ts_parse(int index, const void *bytes, int length) {
    if (!xn_ts_name(index) || length < 0 || (!bytes && length)) return NULL;
    TSParser *parser = ts_parser_new();
    if (!parser) return NULL;
    char *expression = NULL;
    if (ts_parser_set_language(parser, languages[index].load())) {
        TSTree *tree = ts_parser_parse_string(parser, NULL, bytes ? bytes : "", length);
        if (tree) {
            expression = ts_node_string(ts_tree_root_node(tree));
            ts_tree_delete(tree);
        }
    }
    ts_parser_delete(parser);
    return expression;
}

static TSQuery *query_for(int index, const void *scm, int size) {
    if (!xn_ts_name(index) || size < 0 || (!scm && size)) return NULL;
    uint32_t offset;
    TSQueryError error;
    return ts_query_new(languages[index].load(), scm ? scm : "", size, &offset, &error);
}

int32_t *xn_ts_highlight(int index, const void *text, int length, const void *scm, int size, int *count) {
    if (length < 0 || (!text && length) || !count) return NULL;
    TSQuery *query = query_for(index, scm, size);
    if (!query) return NULL;
    int32_t *result = highlight_captures(languages[index].load(), query, text ? text : "", length, count);
    ts_query_delete(query);
    return result;
}

bool xn_ts_capture_names(int index, const void *scm, int size, void *context, xn_ts_name_visitor visit) {
    TSQuery *query = query_for(index, scm, size);
    if (!query) return false;
    uint32_t count = ts_query_capture_count(query);
    for (uint32_t i = 0; i < count; ++i) {
        uint32_t length;
        const char *name = ts_query_capture_name_for_id(query, i, &length);
        visit(context, name, (int)length);
    }
    ts_query_delete(query);
    return true;
}

void xn_ts_free(void *result) { free(result); }
