/* Minimal ABI declarations for the standalone, non-Python RGB resampling core.
 * No CPython code or runtime is linked. Upstream Pillow files remain unmodified. */
#ifndef SWP_PYTHON_SHIM_H
#define SWP_PYTHON_SHIM_H
#include <stddef.h>
#include <limits.h>
#include <stdlib.h>
#include <string.h>
#define HAVE_PROTOTYPES 1
#define STDC_HEADERS 1
typedef struct _object PyObject;
typedef ptrdiff_t Py_ssize_t;
#endif
