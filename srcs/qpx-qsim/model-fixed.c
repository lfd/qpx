/* SPDX-License-Identifier: GPL-2.0-only */
/* Every measurement reads 1; there is no state, so gates are dropped. */

#include "qsim.h"

static int width;

const char *model_name(void)
{
	return "fixed-1";
}

void model_seed(unsigned int seed)
{
	(void)seed;
}

void model_drop(void)
{
	width = 0;
}

int model_reset(int qubits)
{
	if (qubits < 0)
		return -1;
	width = qubits;
	return 0;
}

static int in_reg(int q)
{
	return q >= 0 && q < width;
}

int model_rx(int q, double angle)
{
	(void)angle;
	return in_reg(q) ? 0 : -1;
}

int model_rz(int q, double angle)
{
	(void)angle;
	return in_reg(q) ? 0 : -1;
}

int model_cz(int control, int target)
{
	if (!in_reg(control) || !in_reg(target) || control == target)
		return -1;
	return 0;
}

int model_measure(int q, int *bit)
{
	if (!in_reg(q))
		return -1;
	*bit = 1;
	return 0;
}

int model_state_width(void)
{
	return -1;
}

int model_state_terms(void)
{
	return 0;
}

void model_state_term(int i, unsigned long long *basis, double *re, double *im)
{
	(void)i;
	(void)basis;
	(void)re;
	(void)im;
}
