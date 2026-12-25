/*
 * Self-contained standard JNI C ABI header (JNI 1.1..21) for xbeichen-paper-bridge.
 * Allows building the Pure-Blood cdylib without hardcoding host-specific JDK paths.
 * Slot indices match the frozen JNI Specification vtable layout (verified against OpenJDK 25).
 * Licensed under GPLv3 (see repository root LICENSE).
 */
#ifndef XB_JNI_ABI_H
#define XB_JNI_ABI_H

#include <stddef.h>
#include <stdint.h>

typedef uint8_t jboolean;
typedef int8_t jbyte;
typedef uint16_t jchar;
typedef int16_t jshort;
typedef int32_t jint;
typedef int64_t jlong;
typedef float jfloat;
typedef double jdouble;
typedef jint jsize;

typedef void *jobject;
typedef jobject jclass;
typedef jobject jthrowable;
typedef jobject jstring;
typedef jobject jarray;
typedef jarray jbyteArray;
typedef void *jmethodID;
typedef void *jfieldID;

#define JNI_FALSE 0
#define JNI_TRUE 1

#define JNI_OK 0
#define JNI_ERR (-1)
#define JNI_EDETACHED (-2)
#define JNI_EVERSION (-3)
#define JNI_ENOMEM (-4)
#define JNI_EEXIST (-5)
#define JNI_EINVAL (-6)

#define JNI_VERSION_21 0x00150000

typedef struct {
    char *name;
    char *signature;
    void *fnPtr;
} JNINativeMethod;

typedef struct {
    char *optionString;
    void *extraInfo;
} JavaVMOption;

typedef struct {
    jint version;
    jint nOptions;
    JavaVMOption *options;
    jboolean ignoreUnrecognized;
} JavaVMInitArgs;

typedef struct JNIInvokeInterface_ {
    void *reserved0;
    void *reserved1;
    void *reserved2;
    jint (*DestroyJavaVM)(void *vm);
    jint (*AttachCurrentThread)(void *vm, void **penv, void *args);
    jint (*DetachCurrentThread)(void *vm);
    jint (*GetEnv)(void *vm, void **penv, jint version);
    jint (*AttachCurrentThreadAsDaemon)(void *vm, void **penv, void *args);
} JNIInvokeInterface_;

typedef const struct JNIInvokeInterface_ *JavaVM;
typedef void *const *JNIEnv;

/* Exact JNIEnv vtable function-slot indices (frozen since JNI 1.1/1.2). */
#define XB_JNI_IDX_GET_VERSION 4
#define XB_JNI_IDX_FIND_CLASS 6
#define XB_JNI_IDX_EXCEPTION_OCCURRED 15
#define XB_JNI_IDX_EXCEPTION_DESCRIBE 16
#define XB_JNI_IDX_EXCEPTION_CLEAR 17
#define XB_JNI_IDX_PUSH_LOCAL_FRAME 19
#define XB_JNI_IDX_POP_LOCAL_FRAME 20
#define XB_JNI_IDX_NEW_GLOBAL_REF 21
#define XB_JNI_IDX_DELETE_GLOBAL_REF 22
#define XB_JNI_IDX_DELETE_LOCAL_REF 23
#define XB_JNI_IDX_GET_STATIC_METHOD_ID 113
#define XB_JNI_IDX_CALL_STATIC_OBJECT_METHOD 114
#define XB_JNI_IDX_CALL_STATIC_BOOLEAN_METHOD 117
#define XB_JNI_IDX_CALL_STATIC_INT_METHOD 129
#define XB_JNI_IDX_CALL_STATIC_LONG_METHOD 132
#define XB_JNI_IDX_CALL_STATIC_VOID_METHOD 141
#define XB_JNI_IDX_NEW_STRING_UTF 167
#define XB_JNI_IDX_GET_STRING_UTF_LENGTH 168
#define XB_JNI_IDX_GET_STRING_UTF_CHARS 169
#define XB_JNI_IDX_RELEASE_STRING_UTF_CHARS 170
#define XB_JNI_IDX_GET_ARRAY_LENGTH 171
#define XB_JNI_IDX_NEW_BYTE_ARRAY 176
#define XB_JNI_IDX_GET_BYTE_ARRAY_REGION 200
#define XB_JNI_IDX_SET_BYTE_ARRAY_REGION 208
#define XB_JNI_IDX_REGISTER_NATIVES 215
#define XB_JNI_IDX_UNREGISTER_NATIVES 216
#define XB_JNI_IDX_EXCEPTION_CHECK 228

/* Typed helper wrappers around JNIEnv function slots. */
typedef jint (*xb_jni_GetVersion_t)(JNIEnv *);
typedef jclass (*xb_jni_FindClass_t)(JNIEnv *, const char *);
typedef jthrowable (*xb_jni_ExceptionOccurred_t)(JNIEnv *);
typedef void (*xb_jni_ExceptionDescribe_t)(JNIEnv *);
typedef void (*xb_jni_ExceptionClear_t)(JNIEnv *);
typedef jint (*xb_jni_PushLocalFrame_t)(JNIEnv *, jint);
typedef jobject (*xb_jni_PopLocalFrame_t)(JNIEnv *, jobject);
typedef jobject (*xb_jni_NewGlobalRef_t)(JNIEnv *, jobject);
typedef void (*xb_jni_DeleteGlobalRef_t)(JNIEnv *, jobject);
typedef void (*xb_jni_DeleteLocalRef_t)(JNIEnv *, jobject);
typedef jmethodID (*xb_jni_GetStaticMethodID_t)(JNIEnv *, jclass, const char *, const char *);
typedef jobject (*xb_jni_CallStaticObjectMethod_t)(JNIEnv *, jclass, jmethodID, ...);
typedef jboolean (*xb_jni_CallStaticBooleanMethod_t)(JNIEnv *, jclass, jmethodID, ...);
typedef jint (*xb_jni_CallStaticIntMethod_t)(JNIEnv *, jclass, jmethodID, ...);
typedef jlong (*xb_jni_CallStaticLongMethod_t)(JNIEnv *, jclass, jmethodID, ...);
typedef void (*xb_jni_CallStaticVoidMethod_t)(JNIEnv *, jclass, jmethodID, ...);
typedef jstring (*xb_jni_NewStringUTF_t)(JNIEnv *, const char *);
typedef jsize (*xb_jni_GetStringUTFLength_t)(JNIEnv *, jstring);
typedef const char *(*xb_jni_GetStringUTFChars_t)(JNIEnv *, jstring, jboolean *);
typedef void (*xb_jni_ReleaseStringUTFChars_t)(JNIEnv *, jstring, const char *);
typedef jsize (*xb_jni_GetArrayLength_t)(JNIEnv *, jarray);
typedef jbyteArray (*xb_jni_NewByteArray_t)(JNIEnv *, jsize);
typedef void (*xb_jni_GetByteArrayRegion_t)(JNIEnv *, jbyteArray, jsize, jsize, jbyte *);
typedef void (*xb_jni_SetByteArrayRegion_t)(JNIEnv *, jbyteArray, jsize, jsize, const jbyte *);
typedef jint (*xb_jni_RegisterNatives_t)(JNIEnv *, jclass, const JNINativeMethod *, jint);
typedef jint (*xb_jni_UnregisterNatives_t)(JNIEnv *, jclass);
typedef jboolean (*xb_jni_ExceptionCheck_t)(JNIEnv *);

#define XB_JNI_FN(env, idx, ty) ((ty)((*(env))[(idx)]))

#endif /* XB_JNI_ABI_H */
