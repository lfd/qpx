/* SPDX-License-Identifier: GPL-2.0-only */
/* A libquantum state vector in float; every client sees the same rounding. */

#include <complex.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>

#include "quantum.h"
#include "qsim.h"

/* 2^30 amplitudes is where the machine, not the model, gives up. */
#define QSIM_QUBITS_MAX	30
#define NAME_MAX_LEN	64

static quantum_reg reg;
static int reg_width;
static char name[NAME_MAX_LEN];

const char *model_name(void)
{
	snprintf(name, sizeof(name), "libquantum-%s", quantum_get_version());
	return name;
}

void model_seed(unsigned int seed)
{
	srand(seed);
}

void model_drop(void)
{
	if (reg_width)
		quantum_delete_qureg(&reg);
	reg_width = 0;
}

int model_reset(int qubits)
{
	if (qubits < 0 || qubits > QSIM_QUBITS_MAX)
		return -1;
	model_drop();
	if (qubits) {
		reg = quantum_new_qureg(0, qubits);
		reg_width = qubits;
	}
	return 0;
}

static int in_reg(int q)
{
	return q >= 0 && q < reg_width;
}

int model_rx(int q, double angle)
{
	if (!in_reg(q))
		return -1;
	quantum_r_x(q, angle, &reg);
	return 0;
}

int model_rz(int q, double angle)
{
	if (!in_reg(q))
		return -1;
	quantum_r_z(q, angle, &reg);
	return 0;
}

/* cond_phase proper is the QFT rotation; the kick at pi is CZ. */
int model_cz(int control, int target)
{
	if (!in_reg(control) || !in_reg(target) || control == target)
		return -1;
	quantum_cond_phase_kick(control, target, M_PI, &reg);
	return 0;
}

int model_measure(int q, int *bit)
{
	if (!in_reg(q))
		return -1;
	*bit = quantum_bmeasure_bitpreserve(q, &reg);
	return 0;
}

int model_state_width(void)
{
	return reg_width;
}

int model_state_terms(void)
{
	return reg_width && reg.state ? reg.size : 0;
}

void model_state_term(int i, unsigned long long *basis, double *re, double *im)
{
	*basis = reg.state[i];
	*re = crealf(reg.amplitude[i]);
	*im = cimagf(reg.amplitude[i]);
}
