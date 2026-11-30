/* SPDX-License-Identifier: GPL-2.0-only */
/*
 * Reading a QAB in place: a view over the caller's buffer, sections as
 * pointer and length into it, nothing copied and nothing allocated. Both
 * images open: a system image of UNIT chunks, or one unit's image.
 * The bound and alignment rules of the chunk stream live here.
 */

#ifndef QPX_QAB_READ_H
#define QPX_QAB_READ_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#define QAB_NO_UNIT	0xffffffffu

struct qab_view {
	const uint8_t *img;
	uint32_t len;
	uint32_t at0;		/* the first section's header offset */
	uint32_t unit;		/* a unit image's id, else QAB_NO_UNIT */
	const char *machine;	/* a unit image's machine, else NULL */
};

/* The envelope, or -1 if the buffer is neither image. */
int qab_open(struct qab_view *v, const void *img, size_t n);

bool qab_is_container(const struct qab_view *v);

/* Whether a unit image is built for the named machine. */
bool qab_machine_is(const struct qab_view *v, const char *machine);

/* The next section at *at (0 to start); a truncated image ends the stream. */
bool qab_section(const struct qab_view *v, uint32_t *at, uint32_t *type,
		 const uint8_t **body, uint32_t *size);

/* The first section of a type, or NULL. */
const void *qab_find(const struct qab_view *v, uint32_t want, uint32_t *size);

/* A system image's next UNIT chunk from *at; a non-unit image is skipped. */
bool qab_unit(const struct qab_view *v, uint32_t *at, struct qab_view *u);

#endif /* QPX_QAB_READ_H */
