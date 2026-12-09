# The demo programs of a bundle, assembled; tools/qpx-build passes the variables.

QPX_BUNDLE := $(dir $(QPX_SYSTEM))
QPX_DEMOS  := $(QPX_BUNDLE)demos
QPX_EE     := $(QPX_DIR)/stage/bin/qpx-ee
QPX_STAMP  := $(QPX_DIR)/.staged

DEMO_QAS_GEN := $(patsubst $(QPX_DEMOS)/qgs/%.qgs,$(QPX_DIR)/demos/%.qas,$(wildcard $(QPX_DEMOS)/qgs/*.qgs))
DEMO_QAB     := $(patsubst $(QPX_DEMOS)/qas/%.qas,$(QPX_DIR)/demos/%.qab,$(wildcard $(QPX_DEMOS)/qas/*.qas)) \
                $(patsubst $(QPX_DEMOS)/qgs/%.qgs,$(QPX_DIR)/demos/%.qab,$(wildcard $(QPX_DEMOS)/qgs/*.qgs))

.PHONY: demos
demos:

# A bundle's own demos: it adds the .qgs it generates to DEMO_GEN.
-include $(QPX_BUNDLE)demos.mk

DEMO_QAS_GEN += $(DEMO_GEN:.qgs=.qas)
DEMO_QAB     += $(DEMO_GEN:.qgs=.qab)

demos: $(DEMO_QAB)

.SECONDARY: $(DEMO_QAS_GEN) $(DEMO_GEN)

$(DEMO_GEN:.qgs=.qas): $(QPX_DIR)/demos/%.qas: $(QPX_DIR)/demos/%.qgs $(QPX_STAMP)
	$(QPX_EE) asm lower $< --system $(QPX_SYSTEM) -o $@

$(QPX_DIR)/demos/%.qas: $(QPX_DEMOS)/qgs/%.qgs $(QPX_SYSTEM) $(QPX_LAYOUT) $(QPX_CALIB) $(SYSTEM_STAMP) $(QPX_STAMP)
	@mkdir -p $(dir $@)
	$(QPX_EE) asm lower $< --system $(QPX_SYSTEM) -o $@

$(QPX_DIR)/demos/%.qab: $(QPX_DIR)/demos/%.qas $(QPX_STAMP)
	$(QPX_EE) asm assemble $< -o $@

$(QPX_DIR)/demos/%.qab: $(QPX_DEMOS)/qas/%.qas $(SYSTEM_STAMP) $(QPX_STAMP)
	@mkdir -p $(dir $@)
	$(QPX_EE) asm assemble $< -o $@
