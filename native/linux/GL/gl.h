// Minimal GL types for the headless Linux build (cudaGL.h and the host's PBO interop signatures need them; nothing
// GL runs there). Used only when the system has no GL headers: -I native/linux comes after the system paths.
#pragma once
typedef unsigned int GLenum;
typedef unsigned int GLuint;
typedef int GLint;
typedef int GLsizei;
typedef unsigned char GLboolean;
typedef void GLvoid;
