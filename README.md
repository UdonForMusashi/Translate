# Fate Café

Fate Café é um aplicativo Android para baixar e aplicar traduções de jogos.
O aplicativo baixa a tradução de Fate/Grand Order (NA e JP) pelo catálogo
[Fate Café](https://translate.sakurasaber.com/v1/catalog.json). Blue Archive
Global usa o perfil ``ba`` desse mesmo catálogo e baixa o ZIP imutável do R2.

Confira a [nova interface e as capturas do aplicativo](docs/interface.md).
As [melhorias da versão 0.8.0](docs/downloads-and-catalog.md) incluem catálogo
com versões, escolhas salvas por jogo, progresso detalhado, download com
notificação e retomada, e diagnóstico copiável.

O Fate Café abre somente o ZIP externo para autenticar o manifesto e preparar
os arquivos declarados. Os arquivos do jogo são tratados como dados binários
opacos: o aplicativo não extrai, abre ou descompila o conteúdo interno dos
`.bin`, BFAA ou `ExcelDB.db`.

Atualmente, o aplicativo oferece suporte a **Fate/Grand Order** nos servidores
da América do Norte (NA) e do Japão (JP), além de **Blue Archive** no servidor
Global.

## Como usar

É necessário ter conexão com a internet para consultar e baixar a tradução mais
recente.

O método de acesso depende da versão do Android:

- **Android 7, 8 ou 9:** o Fate Café solicita a permissão de armazenamento do
  próprio sistema e aplica a tradução sem Shizuku. Isso inclui instâncias do
  BlueStacks baseadas no Android 7.1.2.
- **Android 10 ou mais recente:** é necessário instalar, iniciar e autorizar o
  aplicativo **Shizuku** para que o Fate Café acesse os arquivos do jogo.

## Tradução de Blue Archive

No Blue Archive Global, o aplicativo baixa o pacote PT-BR mais recente e
substitui o banco de textos do jogo. Abra o Blue Archive e conclua o download
inicial dos recursos antes de instalar a tradução. Feche completamente o jogo
durante a instalação.

A tradução foi preparada com o modelo **GPT-5.6-Sol** a partir dos textos
originais em coreano, preservando os termos usados na versão Global. A
cobertura atual do projeto é:

- **Prólogo:** completo.
- **Volume 1 — Foreclosure Task Force:** capítulos 1, 2 e 3 completos, com 20,
  20 e 43 episódios, respectivamente.
- **Volume 2 — Clockwork Flower Pavane:** capítulos 1 e 2 traduzidos, com 20 e
  25 episódios, respectivamente.
- **Volume 3 — Eden Treaty:** capítulos 1, 2, 3 e 4 completos, com 17, 20, 25 e
  27 episódios, respectivamente.
- **Volume 4 — Rabbit of Caerbannog:** capítulo 1 completo, com 20 episódios
  traduzidos diretamente do coreano.

## Dublagem de Fate/Grand Order

Em **Instalar**, abra **Dublagem**, selecione **PT-BR · KeiBr** e toque em **Baixar dublagem**. Baixe os dados de voz no jogo antes da instalação e feche o jogo. A aba **Tradução** continua sendo a opção inicial. Cada combinação de servidor (NA ou JP) e aplicativo (oficial ou BetterFGO) mantém sua própria escolha e seu próprio recibo.

O [catálogo da dublagem](https://translate.sakurasaber.com/v1/dublagens-kei/catalog.json) e a assinatura dos pacotes de áudio são independentes das traduções. O instalador aceita os três bancos de Artoria Saber.

O Fate Café guarda os áudios anteriores em seu armazenamento interno privado, separados por servidor e aplicativo. A limpeza de downloads preserva essas cópias. Se já havia uma dublagem manual, a cópia guarda o áudio que estava no aparelho.

**Use Remover dublagem antes de limpar os dados ou desinstalar o Fate Café.** Essas ações apagam as cópias privadas. A remoção da dublagem restaura os áudios anteriores e preserva os arquivos que o jogo tiver atualizado.

## Tradução de Fate/Grand Order

Todo o conteúdo em português incluído nos pacotes de Fate/Grand Order foi
traduzido pela comunidade **Fate Café**.

Além dos roteiros, os pacotes atuais incluem dados textuais dos Servos, como
nomes, perfis, habilidades, Noble Phantasms e falas de My Room disponíveis em
cada servidor. Os arquivos de áudio não são modificados.

Para cada região, o aplicativo permite escolher se a tradução será instalada
no Fate/Grand Order oficial ou na pasta independente do cliente BetterFGO. Os
dois destinos são tratados separadamente pelo instalador e pela desinstalação.

A lista abaixo corresponde ao conteúdo presente nos pacotes atuais. Alguns
roteiros mais recentes existem somente no servidor JP, enquanto outros já estão
disponíveis nos dois servidores.

### História disponível em NA e JP

- Prólogo e Fuyuki.
- Singularidades: Orléans, Septem, Okeanos, Londres, América do Norte, Camelot,
  Babilônia e Solomon.
- Epic of Remnant: Shinjuku, Agartha, Shimousa e Salem.
- Prólogo dos Lostbelts.
- Lostbelt 1: Anastasia.
- Lostbelt 2: Götterdämmerung.
- Lostbelt 3: SIN.
- Lostbelt 4: Yuga Kshetra.
- Lostbelt 5: Atlantis e Olympus.
- Heian-kyo.
- Lostbelt 6: Avalon le Fae.
- Tunguska Sanctuary.
- Traum.
- Lostbelt 7: Nahui Mictlan.
- Prólogo de Ordeal Call, Bleached Earth, Paper Moon, Id e Archetype Inception.
- Prison Tower, Christmas in the Underworld, SE.RA.PH, Ooku, Imaginary Scramble
  e a história VIP de Summer 9.

### Eventos disponíveis em NA e JP

- **Summer:** Summer 1, Summer 2, Servant Summer Festival: Luluhawa (Summer 3),
  Summer 4, Summer 5, Chaldea Summer Adventure (Summer 6), Summer 7, Summer 8 e
  Summer 9.
- **GUDAGUDA:** Honnouji, Meiji Restoration, Imperial Capital Holy Grail, Final
  Honnouji, Yamatai-koku 2020, Close Call 2021, Shin Yamatai-koku 2022 e Super
  Goryokaku.
- **Natal:** Almost Weekly Santa Alter, The Little Santa Alter, Samba Night Holy
  Night, Nightingale's Christmas Carol, The Glorious Path to Santa Claus,
  Making Christmas Party e Snow Plains Merry Christmas.
- **Halloween:** Halloween da Liz Caster, Halloween Comeback, Himeji Castle War,
  Halloween Trilogy, Halloween Rising e Halloween Rebellion of 108 People.
- **Valentine:** Chocolate Lady's Commotion, Prosperous Chocolate Gardens,
  Murasaki Shikibu e os 7 Livros Amaldiçoados, Chaldea Bitter Valentine,
  Manannan's Souvenir Valentines, Miss Johanna and Unconfirmed Love e o pacote
  Valentine 2026 PT-BR.
- **Chaldea Boys Collection:** An Old Spider Spins Webs of Memory, Tales of
  Chaldean Heavy Industries e Charlemagne's Montjoie Chivalrism.
- **Battle in New York:** edições de 2018, 2019 e 2022.
- **Colaborações:** Fate/Zero Accel Zero Order, Kara no Kyoukai, Prisma Illya,
  Fate/Apocrypha, Case Files, Fate/Requiem, Learning with Manga, Waltz in the
  Moonlight/Lostroom, Mahoyo e Lilim Harlot.
- **Outros eventos:** 15 Bespectacled Intellectuals, A Meihousou Most Foul,
  Akihabara Explosion, Chaldea Faerie Knight Cup, Da Vinci e as 7 Imitações de
  Espíritos Heroicos, Dancing Dragon Castle, Enma-tei, Fuun Karakuri Illya's
  Castle, Journey to the West, Little Big Tengu, Moon Goddess, Murder at the
  Kogetsukan, Mystic Eyes Symphony, Nanmei Yumihari Hakkenden, Onigashima,
  Oniland, Rashomon, Saber Wars, Saber Wars II, Sea Monster Crisis, Slapstick
  Museum, Sugoroku das Fadas, The Tale of Setsubun, Wandjina World Tour e
  Waxing Moon.

### Conteúdo adicional disponível no JP

- Ordeal Call 4: Trinity Metatronius.
- Past Chaldea.
- Prólogo e conclusão do Final Chapter, incluindo After Time Beginning.
- Summer 10 e Summer 11.
- CBC 2025: His Name Is Dante e CBC 2026: My Kind of Abduction.
- Chaldean Floralia.
- Christmas 2024: Pohjola's Christmas Eve.
- Colaboração com Fate/strange Fake.
- Final Halloween 2025: The Shining Diva in the Pumpkin Planet.
- GUDAGUDA Shinsengumi: The End.
- Indra's Great Trials.
- My Little Dragon.
- Mystery House Crafters.
- Space Phantasmoon.
- Valentine 2025: Ono-no-Komachi Kokinshō e Valentine 2026: Demeter.
- Vanished Beginning.
- Waiting for You at the End of Spring.
- Wings of Lacrimation.

## Comunidade

Participe da comunidade **União Fate Café** no Discord:
[discord.gg/E2UJh7zwzy](https://discord.gg/E2UJh7zwzy)

## Aviso

Não nos responsabilizamos por eventuais banimentos ou outras penalidades
aplicadas à conta do usuário em decorrência do uso do aplicativo ou das
traduções.
