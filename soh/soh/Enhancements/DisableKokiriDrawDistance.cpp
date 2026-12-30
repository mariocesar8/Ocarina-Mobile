#include "soh/Enhancements/game-interactor/GameInteractor.h"
#include "soh/ShipInit.hpp"

void RegisterDisableKokiriDrawDistance() {
    // Ocarina Mobile: os Kokiri (En_Ko, Mido, Saria) tem um fade proprio de
    // ~180-400 unidades que o multiplicador de distancia nao escala: em 5x
    // o corpo sumia e so a fadinha (ator separado, En_Elf) aparecia. Como o
    // launcher nao expoe a caixa separada "Disable Kokiri Fade" do menu
    // interno, aumentar a distancia de renderizacao ja desliga o fade junto.
    COND_VB_SHOULD(VB_FADE_KOKIRI,
                   CVarGetInteger(CVAR_ENHANCEMENT("DisableKokiriDrawDistance"), 0) ||
                       CVarGetInteger(CVAR_ENHANCEMENT("DisableDrawDistance"), 1) > 1,
                   { *should = false; });
}

static RegisterShipInitFunc initFunc(RegisterDisableKokiriDrawDistance,
                                     { CVAR_ENHANCEMENT("DisableKokiriDrawDistance"),
                                       CVAR_ENHANCEMENT("DisableDrawDistance") });
