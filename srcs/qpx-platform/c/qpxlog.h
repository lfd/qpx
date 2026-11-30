/* SPDX-License-Identifier: GPL-2.0-only */
/* Tagged, flushed lines for the qpx modules; define QPX_LOG_TAG first. */

#ifndef QPXLOG_H
#define QPXLOG_H

#include <stdarg.h>
#include <stdio.h>

#ifndef QPX_LOG_TAG
#error "define QPX_LOG_TAG before including qpxlog.h"
#endif

__attribute__((format(printf, 2, 0)))
static inline void qpx_say(FILE *f, const char *fmt, va_list ap)
{
	fprintf(f, "[" QPX_LOG_TAG "] ");
	vfprintf(f, fmt, ap);
	fflush(f);
}

__attribute__((format(printf, 1, 2)))
static inline void qpx_print(const char *fmt, ...)
{
	va_list ap;

	va_start(ap, fmt);
	qpx_say(stdout, fmt, ap);
	va_end(ap);
}

__attribute__((format(printf, 1, 2)))
static inline void qpx_err(const char *fmt, ...)
{
	va_list ap;

	va_start(ap, fmt);
	qpx_say(stderr, fmt, ap);
	va_end(ap);
}

/* The same, tagged by the speaker: one file can hold several decoders. */
__attribute__((format(printf, 3, 0)))
static inline void qpx_say_as(FILE *f, const char *who, const char *fmt,
			      va_list ap)
{
	fprintf(f, "[%s] ", who);
	vfprintf(f, fmt, ap);
	fflush(f);
}

__attribute__((format(printf, 2, 3)))
static inline void qpx_print_as(const char *who, const char *fmt, ...)
{
	va_list ap;

	va_start(ap, fmt);
	qpx_say_as(stdout, who, fmt, ap);
	va_end(ap);
}

__attribute__((format(printf, 2, 3)))
static inline void qpx_err_as(const char *who, const char *fmt, ...)
{
	va_list ap;

	va_start(ap, fmt);
	qpx_say_as(stderr, who, fmt, ap);
	va_end(ap);
}

#endif
