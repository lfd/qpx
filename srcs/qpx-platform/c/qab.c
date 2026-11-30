/* SPDX-License-Identifier: GPL-2.0-only */

#include <string.h>

#include "qab.h"
#include "qpx_qab.h"

#define QAB_UNIT_HEADER	(8 + QAB_MACHINE_LEN)

static uint32_t rd32(const uint8_t *p)
{
	return (uint32_t)p[0] | (uint32_t)p[1] << 8 |
	       (uint32_t)p[2] << 16 | (uint32_t)p[3] << 24;
}

int qab_open(struct qab_view *v, const void *img, size_t n)
{
	v->img = img;
	if (!v->img || n < 8 || n > 0xffffffffu)
		return -1;
	v->len = (uint32_t)n;
	switch (rd32(v->img)) {
	case QAB_MAGIC:
		v->at0 = 4;
		v->unit = QAB_NO_UNIT;
		v->machine = NULL;
		return 0;
	case QAB_UNIT_MAGIC:
		if (n < QAB_UNIT_HEADER || v->img[4 + QAB_MACHINE_LEN - 1])
			return -1;
		v->at0 = QAB_UNIT_HEADER;
		v->machine = (const char *)v->img + 4;
		v->unit = rd32(v->img + 4 + QAB_MACHINE_LEN);
		return 0;
	}
	return -1;
}

bool qab_is_container(const struct qab_view *v)
{
	return v->unit == QAB_NO_UNIT;
}

bool qab_machine_is(const struct qab_view *v, const char *machine)
{
	return v->machine && !strcmp(v->machine, machine);
}

bool qab_section(const struct qab_view *v, uint32_t *at, uint32_t *type,
		 const uint8_t **body, uint32_t *size)
{
	uint32_t a = *at ? *at : v->at0;

	/* Subtractions, so a lying size cannot wrap the comparison. */
	if (a > v->len - 8 || rd32(v->img + a + 4) > v->len - a - 8)
		return false;
	*type = rd32(v->img + a);
	*size = rd32(v->img + a + 4);
	*body = v->img + a + 8;
	a += 8 + *size;
	*at = a + (-a & 3u);
	return true;
}

const void *qab_find(const struct qab_view *v, uint32_t want, uint32_t *size)
{
	uint32_t at = 0, type;
	const uint8_t *body;

	while (qab_section(v, &at, &type, &body, size)) {
		if (type == want)
			return body;
	}
	return NULL;
}

bool qab_unit(const struct qab_view *v, uint32_t *at, struct qab_view *u)
{
	const uint8_t *body;
	uint32_t type, size;
	int err;

	while (qab_section(v, at, &type, &body, &size)) {
		if (type != QAB_SYS_UNIT)
			continue;
		err = qab_open(u, body, size);
		if (err || qab_is_container(u))
			continue;
		return true;
	}
	return false;
}
