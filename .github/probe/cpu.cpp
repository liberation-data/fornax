#include <cstdio>
int main() {   // 0: this machine runs AMX-INT8 and AVX512-VNNI code
    __builtin_cpu_init();
    bool amx = __builtin_cpu_supports("amx-int8"), vnni = __builtin_cpu_supports("avx512vnni");
    printf("amx-int8=%d avx512vnni=%d sapphirerapids=%d\n", amx, vnni, !!__builtin_cpu_is("sapphirerapids"));
    return amx && vnni ? 0 : 1;
}
