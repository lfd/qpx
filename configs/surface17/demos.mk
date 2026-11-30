MEMZ := $(addprefix $(QPX_DIR)/demos/memz, \
          04-physical-lookup.qgs \
          04-frame-window.qgs   04-frame-unionfind.qgs \
          08-physical-lookup.qgs \
          08-frame-window.qgs   08-frame-unionfind.qgs \
          16-physical-lookup.qgs \
          16-frame-window.qgs   16-frame-unionfind.qgs \
          32-physical-lookup.qgs \
          32-frame-window.qgs   32-frame-unionfind.qgs)

DEMO_GEN += $(MEMZ)

$(QPX_DIR)/demos/memz04-physical-lookup.qgs:  MEM_ARGS := --rounds 4  --decoder lookup@15
$(QPX_DIR)/demos/memz04-frame-window.qgs:     MEM_ARGS := --rounds 4  --decoder window@14    --mode frame
$(QPX_DIR)/demos/memz04-frame-unionfind.qgs:  MEM_ARGS := --rounds 4  --decoder unionfind@13 --mode frame
$(QPX_DIR)/demos/memz08-physical-lookup.qgs:  MEM_ARGS := --rounds 8  --decoder lookup@15
$(QPX_DIR)/demos/memz08-frame-window.qgs:     MEM_ARGS := --rounds 8  --decoder window@14    --mode frame
$(QPX_DIR)/demos/memz08-frame-unionfind.qgs:  MEM_ARGS := --rounds 8  --decoder unionfind@13 --mode frame
$(QPX_DIR)/demos/memz16-physical-lookup.qgs:  MEM_ARGS := --rounds 16 --decoder lookup@15
$(QPX_DIR)/demos/memz16-frame-window.qgs:     MEM_ARGS := --rounds 16 --decoder window@14    --mode frame
$(QPX_DIR)/demos/memz16-frame-unionfind.qgs:  MEM_ARGS := --rounds 16 --decoder unionfind@13 --mode frame
$(QPX_DIR)/demos/memz32-physical-lookup.qgs:  MEM_ARGS := --rounds 32 --decoder lookup@15
$(QPX_DIR)/demos/memz32-frame-window.qgs:     MEM_ARGS := --rounds 32 --decoder window@14    --mode frame
$(QPX_DIR)/demos/memz32-frame-unionfind.qgs:  MEM_ARGS := --rounds 32 --decoder unionfind@13 --mode frame

$(MEMZ): tools/qpx-memory $(QPX_SYSTEM) $(QPX_LAYOUT) \
         $(QPX_BUNDLE)code.toml $(QPX_CALIB) $(SYSTEM_STAMP)
	@mkdir -p $(dir $@)
	@tools/qpx-memory --system $(QPX_SYSTEM) $(MEM_ARGS) -o $@
