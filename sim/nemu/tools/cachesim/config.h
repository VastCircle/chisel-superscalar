// 连接方式
#define CONFIG_ORG_DIRECT 1
// 替换算法
#define CONFIG_ALGO_LRU 1
// way number,几路
#define CONFIG_WAY_NUM_BITS 0x00000002
// block size
#define CONFIG_CACHE_BSIZE_BITS 0x00000002
// block number
#define CONFIG_CACHE_BNUM_BITS 0x00000004

#define CONFIG_BLOCK_SIZE   (1 << CONFIG_CACHE_BSIZE_BITS)
#define CONFIG_BLOCK_NUMBER (1 << CONFIG_CACHE_BNUM_BITS)
#define CONFIG_WAY_NUM      (1 << CONFIG_WAY_NUM_BITS)

#define MEM_ADDR_BITS 32

#if  defined(CONFIG_ORG_DIRECT)
#define TAG_BITS (MEM_ADDR_BITS - CONFIG_CACHE_BSIZE_BITS - CONFIG_CACHE_BNUM_BITS)
#define ORG "direct mapped"
#elif defined(COFFIG_ORG_GROUP)
#define TAG_BITS (MEM_ADDR_BITS - CONFIG_CACHE_BSIZE_BITS - CONFIG_CACHE_WAY_NUM_BITS)
#define ORG "set associative"
#elif defined(CONFIG_ORG_FULL)
#define TAG_BITS (MEM_ADDR_BITS - CONFIG_CACHE_BSIZE_BITS)
#define ORG "fully associative"
#endif

#if defined (CONFIG_ALGO_LRU)
#define ALG "Least Recently Used"
#elif defined (CONFIG_ALGO_FIFO)
#define ALG "First In, First Out"
#elif defined (CONFIG_ALGO_LFU)
#define ALG "Least Frequently Used"
#elif defined (CONFIG_ALGO_Random)
#define ALG "Random Replacement"
#else 
#define ALG "none"
#endif