#include <cstdio>
#include <cstdlib>
int main(int c, char **) {   // a deliberate heap write 16 bytes past the end
    volatile char * p = (char *) malloc(64);
    p[64 + 16 * c] = 1;
    free((void *) p);
    puts("overflow: survived");
}
