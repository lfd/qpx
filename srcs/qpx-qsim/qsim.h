/* SPDX-License-Identifier: GPL-2.0-only */
/* The model a service offers; an op returns 0, or -1 if it cannot be served. */

#ifndef QSIM_H
#define QSIM_H

const char *model_name(void);
void model_seed(unsigned int seed);
void model_drop(void);
int  model_reset(int qubits);
int  model_rx(int q, double angle);
int  model_rz(int q, double angle);
int  model_cz(int control, int target);
int  model_measure(int q, int *bit);

/* For the view: width -1 is no state vector, terms are non-zero amplitudes. */
int  model_state_width(void);
int  model_state_terms(void);
void model_state_term(int i, unsigned long long *basis, double *re, double *im);

#endif
