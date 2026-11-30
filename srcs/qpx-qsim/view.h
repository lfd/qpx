/* SPDX-License-Identifier: GPL-2.0-only */
/* Eye-candy: a Bloch sphere per qubit, outside the protocol and the model. */

#ifndef QSIM_VIEW_H
#define QSIM_VIEW_H

#define QSIM_REDRAW_MS 50

#define QSIM_RADIUS_MIN 2
#define QSIM_RADIUS_MAX 8
#define QSIM_RADIUS_DEFAULT 3

enum view_mode { VIEW_AUTO, VIEW_ON, VIEW_OFF };

void view_init(enum view_mode mode, int radius);
void view_tick(int force);
int  view_pending(void);

#endif
