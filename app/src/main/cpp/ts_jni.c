// The whole JNI surface for code highlighting: stateless calls that parse a
// code block, run a highlight query (.scm) and return flat capture spans, so
// no native handles ever cross the boundary and there are no lifetimes to leak.
#include <jni.h>
#include "ts_highlight.h"

const TSLanguage *tree_sitter_asm(void);
const TSLanguage *tree_sitter_bash(void);
const TSLanguage *tree_sitter_c(void);
const TSLanguage *tree_sitter_cpp(void);
const TSLanguage *tree_sitter_css(void);
const TSLanguage *tree_sitter_diff(void);
const TSLanguage *tree_sitter_dockerfile(void);
const TSLanguage *tree_sitter_go(void);
const TSLanguage *tree_sitter_html(void);
const TSLanguage *tree_sitter_java(void);
const TSLanguage *tree_sitter_javascript(void);
const TSLanguage *tree_sitter_json(void);
const TSLanguage *tree_sitter_kotlin(void);
const TSLanguage *tree_sitter_lua(void);
const TSLanguage *tree_sitter_php_only(void);
const TSLanguage *tree_sitter_python(void);
const TSLanguage *tree_sitter_rust(void);
const TSLanguage *tree_sitter_toml(void);
const TSLanguage *tree_sitter_typescript(void);
const TSLanguage *tree_sitter_xml(void);
const TSLanguage *tree_sitter_yaml(void);

typedef struct {
    const char *name;
    const TSLanguage *(*fn)(void);
} LangEntry;

static const LangEntry LANGS[] = {
    {"asm", tree_sitter_asm},
    {"bash", tree_sitter_bash},
    {"c", tree_sitter_c},
    {"cpp", tree_sitter_cpp},
    {"css", tree_sitter_css},
    {"diff", tree_sitter_diff},
    {"dockerfile", tree_sitter_dockerfile},
    {"go", tree_sitter_go},
    {"html", tree_sitter_html},
    {"java", tree_sitter_java},
    {"javascript", tree_sitter_javascript},
    {"json", tree_sitter_json},
    {"kotlin", tree_sitter_kotlin},
    {"lua", tree_sitter_lua},
    {"php", tree_sitter_php_only},
    {"python", tree_sitter_python},
    {"rust", tree_sitter_rust},
    {"toml", tree_sitter_toml},
    {"typescript", tree_sitter_typescript},
    {"xml", tree_sitter_xml},
    {"yaml", tree_sitter_yaml},
};

static const TSLanguage *lang_for(JNIEnv *env, jstring jlang) {
    const char *name = (*env)->GetStringUTFChars(env, jlang, NULL);
    if (!name) return NULL;
    const TSLanguage *result = NULL;
    for (size_t i = 0; i < sizeof(LANGS) / sizeof(LANGS[0]); i++) {
        if (strcmp(LANGS[i].name, name) == 0) {
            result = LANGS[i].fn();
            break;
        }
    }
    (*env)->ReleaseStringUTFChars(env, jlang, name);
    return result;
}

static TSQuery *make_query(const TSLanguage *lang, JNIEnv *env, jbyteArray jscm,
                           uint32_t *err_offset, TSQueryError *err_type) {
    jsize len = (*env)->GetArrayLength(env, jscm);
    jbyte *scm = (*env)->GetByteArrayElements(env, jscm, NULL);
    if (!scm) return NULL;
    TSQuery *query = ts_query_new(lang, (const char *)scm, (uint32_t)len, err_offset, err_type);
    (*env)->ReleaseByteArrayElements(env, jscm, scm, JNI_ABORT);
    return query;
}

// -> flat [startByte, endByte, captureIndex] triples, or null on unknown
//    language / malformed query.
JNIEXPORT jintArray JNICALL
Java_com_xnotes_platform_TreeSitterNative_nativeHighlight(
    JNIEnv *env, jclass cls, jstring jlang, jbyteArray jtext, jbyteArray jscm) {
    const TSLanguage *lang = lang_for(env, jlang);
    if (!lang) return NULL;

    uint32_t err_offset;
    TSQueryError err_type;
    TSQuery *query = make_query(lang, env, jscm, &err_offset, &err_type);
    if (!query) return NULL;

    jsize text_len = (*env)->GetArrayLength(env, jtext);
    jbyte *text = (*env)->GetByteArrayElements(env, jtext, NULL);
    if (!text) {
        ts_query_delete(query);
        return NULL;
    }

    int count;
    int32_t *buf = highlight_captures(lang, query, (const char *)text, (uint32_t)text_len, &count);
    jintArray out = NULL;
    if (buf) {
        out = (*env)->NewIntArray(env, count);
        if (out) (*env)->SetIntArrayRegion(env, out, 0, count, buf);
        free(buf);
    }
    ts_query_delete(query);
    (*env)->ReleaseByteArrayElements(env, jtext, text, JNI_ABORT);
    return out;
}

// -> the query's capture names, indexed by the captureIndex nativeHighlight emits.
JNIEXPORT jobjectArray JNICALL
Java_com_xnotes_platform_TreeSitterNative_nativeCaptureNames(
    JNIEnv *env, jclass cls, jstring jlang, jbyteArray jscm) {
    const TSLanguage *lang = lang_for(env, jlang);
    if (!lang) return NULL;
    uint32_t err_offset;
    TSQueryError err_type;
    TSQuery *query = make_query(lang, env, jscm, &err_offset, &err_type);
    if (!query) return NULL;

    uint32_t count = ts_query_capture_count(query);
    jclass str = (*env)->FindClass(env, "java/lang/String");
    jobjectArray out = (*env)->NewObjectArray(env, (jsize)count, str, NULL);
    for (uint32_t i = 0; out && i < count; i++) {
        uint32_t len;
        const char *name = ts_query_capture_name_for_id(query, i, &len);
        char *copy = malloc(len + 1);
        if (copy) {
            memcpy(copy, name, len);
            copy[len] = 0;
            jstring jname = (*env)->NewStringUTF(env, copy);
            (*env)->SetObjectArrayElement(env, out, (jsize)i, jname);
            (*env)->DeleteLocalRef(env, jname);
            free(copy);
        }
    }
    ts_query_delete(query);
    return out;
}

