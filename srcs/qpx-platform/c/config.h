/* SPDX-License-Identifier: GPL-2.0-only */

#ifndef QPX_CONFIG_H
#define QPX_CONFIG_H

#include <stdint.h>

#define QPX_SYSTEM_ENV	"QPX_SYSTEM"

struct qpx_config_system;

/* One claimed mirror segment: a unit's variant, or a decoder's model. */
struct qpx_config_node {
	int segment;
	char *unit;
	char *decoder;
	int latency;
};

struct qpx_config_system *qpx_config_system_read(const char *path);
void qpx_config_system_free(struct qpx_config_system *r);

const char *qpx_config_system_name(const struct qpx_config_system *r);
int qpx_config_num_qubits(const struct qpx_config_system *r);
const char *qpx_config_qubit_name(const struct qpx_config_system *r, int q);
int qpx_config_qubit(const struct qpx_config_system *r, const char *name);
int qpx_config_coupled(const struct qpx_config_system *r, int a, int b);

double qpx_config_waveform_duration(const struct qpx_config_system *r,
				    const char *name);
double qpx_config_readout_duration(const struct qpx_config_system *r);

/* Negative, or NULL, where the system does not say. */
int64_t qpx_config_tick_hz(const struct qpx_config_system *r);
int qpx_config_d_pub(const struct qpx_config_system *r);
int qpx_config_d_ro(const struct qpx_config_system *r);
int qpx_config_control_port(const struct qpx_config_system *r);
const char *qpx_config_qsim_backend(const struct qpx_config_system *r);
int64_t qpx_config_qsim_seed(const struct qpx_config_system *r);

int qpx_config_segments(const struct qpx_config_system *r);
int qpx_config_num_nodes(const struct qpx_config_system *r);
const struct qpx_config_node *
qpx_config_node(const struct qpx_config_system *r, int i);

#endif /* QPX_CONFIG_H */
