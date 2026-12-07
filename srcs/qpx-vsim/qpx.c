/* SPDX-License-Identifier: GPL-2.0-only */
/*
 * qpx - the system's one face toward LiteX and the controller. One module
 * binds every qpx pad, and the order it walks its parts in is the tick.
 */

#include <inttypes.h>
#include <stdlib.h>
#include <string.h>
#include <json-c/json.h>
#include "error.h"
#include "util.h"
#define QPX_LOG_TAG "qpx"
#include "qpxlog.h"

#include "qpx.h"
#include "qpx_ee_regs.h"

static const struct qcp_op qpx_ops[] = {
	QCP_OP("hold",    0, true, 0, qpx_hub_op_hold),
	QCP_OP("go",      0, true, 0, qpx_hub_op_go),
	QCP_OP("load",   -1, true, 1, qpx_sim_op_load),
	QCP_OP("seed",    1, true, 0, qpx_sim_op_seed),
	QCP_OP("inject", -1, true, 0, qpx_sim_op_inject),
};

/* A node owns whatever the link gave it; a unit's handles are pads. */
static void node_free(struct qpx_node *s)
{
	if (!s)
		return;
	free(s->link.shadow);
	free(s->view);
	free(s);
}

/* One node: the key the entry carries says what sits on the segment. */
static int node_one(struct qpx *q, const struct qpx_config_node *n)
{
	int seg = n->segment;
	struct qpx_node *s;
	int ret;

	if (seg >= q->segments) {
		qpx_err("a node on segment %d, outside the %d the mirror carries\n",
			seg, q->segments);
		return RC_INVARG;
	}
	if (q->node[seg]) {
		qpx_err("segment %d is taken\n", seg);
		return RC_INVARG;
	}
	if (n->decoder && n->latency < 0) {
		qpx_err("the decoder on segment %d does not say how long it thinks\n",
			seg);
		return RC_INVARG;
	}
	if (!n->decoder && !n->unit) {
		qpx_err("segment %d holds neither a unit nor a decoder\n", seg);
		return RC_INVARG;
	}

	s = calloc(1, sizeof(*s));
	if (!s)
		return RC_NOENMEM;
	s->segment = seg;
	s->role = n->decoder ? QPX_NODE_DECODER : QPX_NODE_UNIT;
	if (n->decoder) {
		ret = qpx_decoder_arm(q, s, n->decoder,
				      (unsigned int)n->latency);
		if (ret != RC_OK) {
			node_free(s);
			return ret;
		}
	}
	q->node[seg] = s;
	return RC_OK;
}

static int node_all(struct qpx *q)
{
	int units = 0, decoders = 0;
	struct qpx_node *s;
	int i, k, ret;

	if (!qpx_config_num_nodes(q->config)) {
		qpx_err("the system holds nobody\n");
		return RC_INVARG;
	}
	for (i = 0; i < qpx_config_num_nodes(q->config); i++) {
		ret = node_one(q, qpx_config_node(q->config, i));
		if (ret != RC_OK)
			return ret;
	}
	for_each_node(q, k, s)
		if (s->role == QPX_NODE_UNIT)
			units++;
		else
			decoders++;
	qpx_print("%d units and %d decoders over %d segments\n", units,
		  decoders, q->segments);
	return RC_OK;
}

static int qpx_new(void **sess, char *args)
{
	int d_pub = 0, d_ro = 100, port = 0;
	struct qcp_config cfg;
	unsigned int seed = 1;
	const char *backend;
	int64_t tick_hz = 0;
	json_object *j, *v;
	struct qpx *q;
	int ret, i;

	if (!sess)
		return RC_INVARG;
	q = calloc(1, sizeof(*q));
	if (!q)
		return RC_NOENMEM;
	q->segments = 1;

	j = json_tokener_parse(args);
	if (!j) {
		qpx_err("could not parse args: %s\n", args);
		free(q);
		return RC_JSERROR;
	}
	/* The path, and what the build baked, to hold the system against. */
	if (json_object_object_get_ex(j, "segments", &v))
		q->segments = json_object_get_int(v);
	if (json_object_object_get_ex(j, "tick_hz", &v))
		tick_hz = json_object_get_int64(v);
	if (!json_object_object_get_ex(j, "config", &v)) {
		qpx_err("no system config in the args\n");
		goto fail;
	}
	q->config = qpx_config_system_read(json_object_get_string(v));
	if (!q->config)
		goto fail;

	if (qpx_config_tick_hz(q->config) != tick_hz ||
	    qpx_config_segments(q->config) != q->segments) {
		qpx_err("built for tick_hz %" PRId64 " and %d segments, the system now says %" PRId64 " and %d: rebuild\n",
			tick_hz, q->segments, qpx_config_tick_hz(q->config),
			qpx_config_segments(q->config));
		goto fail;
	}
	if (qpx_config_d_pub(q->config) >= 0)
		d_pub = qpx_config_d_pub(q->config);
	if (qpx_config_d_ro(q->config) >= 0)
		d_ro = qpx_config_d_ro(q->config);
	if (qpx_config_control_port(q->config) >= 0)
		port = qpx_config_control_port(q->config);
	if (qpx_config_qsim_seed(q->config) >= 0)
		seed = (unsigned int)qpx_config_qsim_seed(q->config);
	backend = qpx_config_qsim_backend(q->config);

	if (q->segments < 1 || q->segments > QPX_UNIT_MASK_BITS) {
		qpx_err("a mirror of %d segments; the architecture ends at %d\n",
			q->segments, QPX_UNIT_MASK_BITS);
		goto fail;
	}
	/* One table owns the address space, so no two can take a segment. */
	q->node = calloc(q->segments, sizeof(*q->node));
	if (!q->node)
		goto fail;
	ret = node_all(q);
	if (ret != RC_OK)
		goto fail;

	ret = qpx_link_init(q, d_pub);
	if (ret != RC_OK)
		goto fail;
	ret = qpx_sim_init(q, backend, seed, d_ro, (uint64_t)tick_hz);
	if (ret != RC_OK)
		goto fail;

	if (port) {
		memset(&cfg, 0, sizeof(cfg));
		cfg.port = port;
		cfg.impl = "qpx";
		cfg.version = "0.3";
		cfg.unit = QCP_UNIT_NONE;
		cfg.ops = qpx_ops;
		cfg.n_ops = (int)ARRAY_SIZE(qpx_ops);
		cfg.ctx = q;
		if (qcp_listen(&q->srv, &cfg) < 0)
			qpx_err("listen on TCP port %d failed\n", port);
		else
			q->serving = 1;
		if (q->serving)
			qpx_print("control on TCP port %d\n", port);
	}

	json_object_put(j);
	*sess = q;
	return RC_OK;
fail:
	json_object_put(j);
	for (i = 0; q->node && i < q->segments; i++)
		node_free(q->node[i]);
	free(q->node);
	qpx_config_system_free(q->config);
	free(q);
	return RC_INVARG;
}

static int qpx_mod_add_pads(void *sess, struct pad_list_s *plist)
{
	struct qpx *q = sess;

	if (!sess || !plist)
		return RC_INVARG;
	if (!strcmp(plist->name, "qpx_clk")) {
		q->clk = qpx_pads_get(plist->pads, plist->name);
		return q->clk ? RC_OK : RC_ERROR;
	}
	if (!strcmp(plist->name, "qpx_t0"))
		return qpx_hub_pads(q, plist->index, plist->pads);
	if (!strcmp(plist->name, "qpx_chan"))
		return qpx_sim_pads(q, plist->index, plist->pads);
	if (!strcmp(plist->name, "qpx_link"))
		return qpx_link_pads(q, plist->index, plist->pads);
	return RC_OK;
}

static int qpx_mod_tick(void *sess, uint64_t time_ps)
{
	struct qpx *q = sess;

	(void)time_ps;
	if (q->serving)
		qcp_poll(&q->srv, 0);
	qpx_hub_tick(q);
	if (!clk_pos_edge(&q->edge, *q->clk))
		return RC_OK;
	qpx_link_tick(q);
	return qpx_sim_tick(q);
}

static int qpx_mod_start(void *b)
{
	(void)b;
	qpx_print("loaded\n");
	return RC_OK;
}

struct ext_module_s qpx_mod = {
	.name     = "qpx",
	.start    = qpx_mod_start,
	.new_sess = qpx_new,
	.add_pads = qpx_mod_add_pads,
	.close    = NULL,
	.tick     = qpx_mod_tick,
};
