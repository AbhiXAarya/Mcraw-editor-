#include <GLES3/gl32.h>
#include <jni.h>
#include <cstdint>

extern "C" {

/**
 * Calls native GLES 3.2 glTexSubImage2D using a byte offset into the currently
 * bound GL_PIXEL_UNPACK_BUFFER (Android's Java GLES30/GLES32 wrappers omit the
 * integer offset overload).
 */
JNIEXPORT void JNICALL
Java_com_example_pipeline_RawGlPipeline_nativeTexSubImage2dPbo(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jint target,
    jint level,
    jint xOffset,
    jint yOffset,
    jint width,
    jint height,
    jint format,
    jint type,
    jlong byteOffset
) {
    glTexSubImage2D(
        static_cast<GLenum>(target),
        static_cast<GLint>(level),
        static_cast<GLint>(xOffset),
        static_cast<GLint>(yOffset),
        static_cast<GLsizei>(width),
        static_cast<GLsizei>(height),
        static_cast<GLenum>(format),
        static_cast<GLenum>(type),
        reinterpret_cast<const void*>(static_cast<uintptr_t>(byteOffset))
    );
}

}  // extern "C"
