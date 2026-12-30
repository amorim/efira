# Cell file (the person's own sites)

The app shows sites from a person's own file on its map (the «Map» section), beside the modem's track: any operator,
any technology, 2G and 3G included. The file stays on the phone; nothing is sent anywhere. One file can hold every
technology at once.

The files live in the map's «Layers» → «My files»: add one, turn one on or off, the technologies shown, the template.
The «?» beside «My files» shows this format in the app.

The app reads two kinds of files:

- **CSV** — the format below (`.csv`, `.txt`, `.tsv`). This is the one to write.
- **CLF** — the CellLocationFile lines other apps use (`MCCMNC;CID;LAC;RNC;lat;lon;0;label;0`, and version 4 with the
  technology and the azimuth), read as they are.

## CSV

One row is one cell. The first line that is not a comment names the columns; the order is free and columns the app
does not know are left alone.

- Separator: `;`, `,` or tab — the one the header line uses most. Fields may be quoted (`"a;b"`, `""` for a quote).
- Text: UTF-8 (a BOM is fine); Windows-1251 is read too.
- Numbers: decimal point; with `;` or tab as the separator a decimal comma is fine in `lat`, `lon`, `azimuth`.
- A line starting with `#` is a comment. Empty lines are skipped.
- Size: no limit of its own. The file is read line by line; its cells are kept in memory, about 40 bytes each with the
  search index, so a whole country (a million cells, 90 MB of CSV) takes some 40 MB. A file with more rows than the
  phone's memory allows is refused, with their number.

### Columns

| Column    | Needed | GSM (2G)              | UMTS (3G)               | LTE (4G)            | NR (5G)                |
|-----------|--------|-----------------------|-------------------------|---------------------|------------------------|
| `tech`    | yes¹   | `GSM`                 | `UMTS`                  | `LTE`               | `NR`                   |
| `mcc`     | yes²   | country code (001)    | …                       | …                   | …                      |
| `mnc`     | yes²   | network code (01)     | …                       | …                   | …                      |
| `site`    | –³     | site name             | site name               | site name           | site name              |
| `operator`| –²     | the network's name    | …                       | …                   | …                      |
| `address` | –⁶     | the site's address    | …                       | …                   | …                      |
| `description` | –⁶ | anything else about the site | …                | …                   | …                      |
| `lat`     | yes    | WGS-84, degrees       | …                       | …                   | …                      |
| `lon`     | yes    | WGS-84, degrees       | …                       | …                   | …                      |
| `area`    | –      | LAC                   | LAC                     | TAC                 | TAC                    |
| `node`    | –      | (empty)               | RNC                     | eNB                 | gNB                    |
| `cell`    | –      | CI                    | C-Id                    | cell id (0–255)     | cell id                |
| `cid`     | –⁴     | CI                    | RNC × 65536 + C-Id      | ECI = eNB × 256 + cell | NCI                 |
| `code`    | –      | BSIC (0–63)           | PSC (0–511)             | PCI (0–503)         | PCI (0–1007)           |
| `channel` | –      | ARFCN (BCCH)          | UARFCN (DL)             | EARFCN (DL)         | NR-ARFCN (SSB / DL)    |
| `band`    | –      | `GSM900`, `DCS1800`   | `B1`, `B8`              | `B3`, `B20`         | `n78`                  |
| `azimuth` | –      | degrees, 0–360, or `omni`⁵ | …                       | …                   | …                      |
| `name`    | –      | the cell's own name   | …                       | …                   | …                      |
| `gnb_bits`| –      |                       |                         |                     | gNB ID length, 22–32 (24 if not given) |
| `accuracy`| –⁷     | metres                | …                       | …                   | …                      |
| `bandwidth` | –    |                       |                         | downlink width, MHz (`20`, `1.4`) | downlink width, MHz (`100`) |
| `ports`   | –      |                       |                         | the eNB's antenna ports (1, 2, 4) | CSI-RS ports⁸ |

1. `tech` takes `GSM`/`2G`, `UMTS`/`WCDMA`/`3G`, `LTE`/`4G`, `NR`/`5G`. Without the column the whole file is one
   technology if its headers say which (`earfcn`, `enb`, `eci`, `tac` → LTE; `uarfcn`, `psc`, `rnc` → UMTS;
   `bsic`, `bcch` → GSM; `nrarfcn`, `gnb`, `nci` → NR).
2. Or `plmn` (`00101`), or `operator` alone: any name. With the codes, `operator` is the network's name in the app
   instead of the one the app has; one row is enough for all of that network. Where its rows give several names, it is
   the one at least half of them give, and the app's where none is: a site's name in each row names no network. Without
   them it is the network itself: its cells are drawn by the name, and the modem matches them whatever network it is on. Only Ukraine's three operators
   (`Kyivstar`, `Vodafone`, `lifecell`, also in Ukrainian) stand for their codes, for sites in Ukraine.
3. Rows with one `site` are one site (cells more than 1.5 km from the rest start another). Without the column a site is
   the place (cells at the same point) of one network, called what its cells' `name`s have in common («12 Mill Lane» for
   «[S1] 12 Mill Lane» and «[S2] 12 Mill Lane»), or the first of them. Sites of one network within 30 m of each other, as the eNB and the
   gNB of a mast often are, are one mark on the map and one card, each under its name.
4. `node` + `cell`, or `cid` alone: either names the cell. Everything but `tech`, the network and the place may be
   left empty — such a cell is drawn, but the modem cannot be matched with it.
5. `omni` is an antenna that looks everywhere, as small cells and indoor systems have: a circle on the map. Anything else
   is no direction: exports write 999 (or leave it empty) where the azimuth is not known.
6. It belongs to the site: the first row of it that has one decides.
7. How far off the place may be, for one that is not known for certain. From 30 m on the site is an approximate one: its
   mark is pale, its name and the distances to it have «~» before them, and its card shows the circle it stands in. The
   app writes it for the sites it places itself ([Collected cells](#collected-cells)).
8. As the network sets them for the phone (2, 4, 8, 32): a figure of the cell's MIMO set-up, not a count of its antennas.

Familiar names are read as the column they mean: `rat`, `technology`; `plmn`, `mccmnc`; `operator`, `carrier`;
`site_name`, `site_id`, `bts`, `nodeb`; `latitude`; `longitude`, `lng`, `long`; `lac`, `tac`, `lac/tac`; `rnc`,
`enb`, `enodeb_id`, `gnb`, `gnodeb_id`; `ci`, `cell_id`, `lcid`; `eci`, `nci`, `uc_id`, `long_cid`; `pci`, `psc`,
`bsic`, `sc`; `arfcn`, `uarfcn`, `earfcn`, `nrarfcn`, `dl_earfcn`, `bcch`; `az`, `direction`; `cell_name`,
`label`; `comment`, `note` for `description`; `bw`; `tx_ports`, `csi_ports`. Ukrainian and Russian headers work too (`широта`, `довгота`, `азимут`, `сайт`, `назва`).

### Colours and shapes

Each operator has a colour and a shape of its own, found by the codes: no two of one country have the same, and a brand
looks alike in every country where it can (Vodafone is a red square, Telekom and T-Mobile a magenta diamond, Orange an
orange triangle). They are in `app/src/main/assets/network_looks.tsv`, about 740 operators of 220 countries; a network that
is not there takes a colour and a shape its country's operators leave free, by its name, so the same in every file. A mast
with only 2G and 3G is drawn hollow. There is no circle: the track's dots are circles.

Others can be chosen in the app: the palette button of «My files», an operator in the file's list of
networks or the mark in a site's card opens 14 colours, any other by its code, and six shapes. The choice is for every
network of that name, in all files, and goes into the backup of the settings; it is not in the file, where it would have
to be in each row. Sites that should look different from the rest (planned ones, say) can be rows without codes, with a
name of their own in `operator`.

A tap on an operator in «My files» takes its sites off the map and out of the search, and back; a long press leaves only
its sites. The modem's cells are named by the hidden ones all the same.

Networks whose marks would cover each other even close up, as on a shared mast, stand side by side, the one with the most
sites first.

### Names on the map

From zoom 13 the sites have their names, next to their marks. The operator's name in front is left out («Vodafone 11134»
is «11134»): the mark says it. A long name is a line with its beginning and end from afar («Berlin…Süd 2»)
and from zoom 15 the whole name in up to three lines, broken at spaces and after `_`, `-`, `/` and the like. Where there is
no room clear of the marks and the other names, a name is not shown; larger sites keep theirs first. The sites of one mast
have a line each, up to three, the first standing out. The site's card always has the whole names. A
[collected](#collected-cells) site that was given a name has its numbers under it from zoom 15 («eNB 1000», «gNB 2000»); a
file's sites have the file's names alone.

### Azimuths on the map

From zoom 13 a site has a petal in each direction its cells' `azimuth` points to, in its operator's colour («Azimuths» in
«My files» turns them off). Directions less than 45° apart are one, their mean: azimuths worked out cell by cell differ
that much on one antenna. The petal's size is not the cell's range but its band, by `channel`: 145 m and 68° wide below
800 MHz, 110 m and 56° at 1800 MHz, 55 m and 32° at 3500 MHz; without `channel`, 97 m and 52°. A direction with several
bands has a petal in a petal. An antenna that looks everywhere (`omni`) has a circle, half as far as the petal would reach. The
sector of the serving cell is brighter, with the cell's own azimuth at its end; those of the carriers it aggregates are a
little brighter than the rest. «Faint», «Clear» and «Bold» under «Azimuths» say how much all of them stand out: bold where
sites are few or the map is dark, faint in a city full of them.

The serving site has a line from the phone, or with «Beam» under «Lines» its sector goes on past the petal as far as the phone
and a little farther, paler the farther out. It is as wide as the band's petal, not the antenna's real beam, which the file does not give. The line
is still there where a beam would not say enough: the phone is outside of it, or the cell has no azimuth or `omni`. Carriers
on other sites and neighbours keep their lines.

### Example

```
# Efira cell file: one row a cell
tech;mcc;mnc;site;address;description;lat;lon;area;node;cell;code;channel;azimuth;name
GSM;001;01;SITE_0001;1 Sample Street, London;Rooftop, three sectors;51.47790;-0.00150;1203;;12345;35;62;120;SITE_0001_G1
UMTS;001;01;SITE_0001;;;51.47790;-0.00150;1203;342;12345;210;10663;120;SITE_0001_U1
LTE;001;01;SITE_0001;;;51.47790;-0.00150;26768;113931;32;51;1500;120;SITE_0001_L18
NR;001;01;SITE_0001;;;51.47790;-0.00150;26768;113931;801;51;643296;120;SITE_0001_N35
GSM;001;02;SITE_0420;;;51.46900;-0.01410;31011;;4021;12;698;240;
```

«CSV template» in «My files» (or «Save template» on its format page) saves these rows as a file to start from.

## What the modem does with it

The modem's pages name the cells by the files that are turned on in «My files»: a serving cell by its identity (`cid`, or
`node` + `cell`; GSM's CI and UMTS's C-Id within their `area`), a neighbour by `channel` + `code` — the nearest such cell
of the files within 60 km. A cell is shown by its site's name, or by its own `name` where the file has none for the site.
The name shows under the cell's row and in the serving panel (a tap opens the site on the
map), the map's lines from the phone go to the file's sites, and it names the track's cells by them. Under the row the
site's address stands after its name, going on under its own start, without its town where that is the nearest site's
(the part after the last comma); a site without an address has its description there.

Channel and code repeat every 4–50 km, so the nearest such cell is the wrong one where the right one is not in the file.
What tells them apart is how many of the network's other sites with that channel are nearer to the phone, which hears only
the nearest few: over 30, and the cell has a «?», as it has when another with the same channel and code is not much
farther; over 100, and it is not named at all.

A cell that gives its identity is never named by a cell of another one: if the files do not have it, it has no name and no
line on the map, though another site may have its channel and code. It is still matched by these where the file's cell has
no number, or the same eNB or gNB with its cells numbered otherwise (a file may not say how long its gNB numbers are).

A carrier used together with the serving cell (carrier aggregation, the 5G cell of NSA) comes from the serving cell's site
or one near it, so it is looked for around that site, not around the phone: over 5 km from it the cell has a «?» and no line
on the map, over 10 km it is not named. While the serving cell's site is not known, the same distances are from the phone.
This also holds in a file with few sites, where hardly any other is nearer.

### In Signaling

A message names cells by channel and code too: the target of a handover, the 5G cell added to LTE, carriers added for
aggregation, the neighbours in a measurement report. They are looked up in the files around the place where the phone was
at that moment (without a fix, around its serving site), so also in a log opened later. The hints in the list have the
node and the cell right after the PCI: «Handover → B3 · PCI 429 (eNB 13321/2)», «5G → n78 · PCI 748 (gNB 5516/222)». The
message's overview lists each cell with its site, azimuth, distance and reported level; a tap opens the site on the map.
The list's search finds messages by these sites as well, by number or by name. An anonymous log has made-up cells, so the
files are left out of it.

## Collected cells

With «Record new data» on (Settings → «My files»; off by default) the phone keeps what the files lack of the LTE and NR
cells it is on: a new cell of an eNB or gNB that a file has, another PCI, channel or TAC of a cell that a file has, and
the cells of sites that no file has ([below](#new-sites)). A new cell has the place, name, address and description of its
site in the file; its azimuth is not known until [set by hand](#names-and-azimuths-by-hand). An eNB whose cells stand more than 100 m apart is left, as is a cell that a file has as
another network's: operators share cells. Neighbours are not collected: they are only a channel and a PCI.

A cell is taken once it is certain which it is, since a modem may give the last cell's identity with the new PCI for tens
of seconds: by its own SIB1, received while the phone is on that PCI; without one (no root), if the identity and the PCI
changed together and have stayed for ten seconds.

The files do not change: the collected cells are a file of their own and lie over them, so a cell's new PCI names it as a
neighbour and the old one no longer does. «Collected» lists them («PCI 585 → 711»), forgets one or all, and shares them
as a CSV in the format above with four more columns: `azimuth_estimate` ([below](#bandwidth-ports-and-azimuth)), `status`
(`new`, `changed`; `known` for one the files have as it is), `first_seen` and `last_seen`. Once a
file that is on has a cell as it was collected, it is no longer kept apart; one whose azimuth was set by hand is, until the
file has an azimuth for it.

«Merge into …» writes them into the app's own copy of the CSV their sites are in (a CLF has no place for a PCI): the PCI,
channel and TAC into the cell's row, a new cell as a row after the first of its eNB or gNB, written the file's way. A new
site comes at the end of the file with the most sites of its network, once its place is set by hand; an approximate one
stays collected. An azimuth set by hand is written where the file has none; the file's own stays. All other lines stay byte
for byte; a file without a column for the PCI, channel, TAC or azimuth gets it after its own. The bandwidth and the ports go into the rows of all cells they are known of. The file it was added from is not touched: «Save a copy», there and in the file's sheet, saves the merged one.

### Bandwidth, ports and azimuth

Of every LTE and NR cell it is on, one the files have as it is too, the phone also keeps the downlink bandwidth and the
antenna ports: of LTE those the eNB sends its reference signals from, of NR the CSI-RS ports. Without root there is the
bandwidth alone. A modem gives another cell's figure now and then, mostly past a handover, so the one it says the most is
taken, once it leads by three readings (against what the networks' own handover messages say: right for 184 cells of 187).
A site's card has them in its columns «BW», «Tx» and «CSI», before what the file says. They do not make a cell a changed one.
Carriers that were only aggregated have none: the modem does not say which cells they are.

Where the files have no azimuth of a cell, it is estimated: the mean direction from the site to the spots, 50 m apart, where
the phone was on it, from 100 m to 6 km away. It is there only once these are spread over 60° or more as seen from the site:
a road past a site shows one edge of a sector as readily as its middle. Against known azimuths that mean is typically 7° off,
and was 17° at most (7 cells of 45 logs; at 30° of spread up to 67° off). Antennas are set to whole tens of degrees (90–97 %
of known sectors) and else to fives, so the mean is given as the nearest ten, or as the five between two («~120°», «~125°»,
«~130°»). A cell heard all around has none. Of a site whose place
is approximate only spots three times as far as that may be off count.

An estimate has «~» before it, in the card, under the cell's row and on the map, where its petal is paler with a dashed edge;
on a mast the files have a direction of about there for, theirs stands alone. It gets better with every pass, and goes where
a file has the azimuth. «Merge into …» does not write it, and in the shared CSV it is in a column of its own, which the app
does not read. The spots, up to 40 a cell, stay in the app's own files and go with «Clear».

### Names and azimuths by hand

The pencil by the title of a collected site's card names it: all the eNBs and gNBs of its mast get the name, in `site` of the
shared CSV and of the merged one, on the map and in the modem's pages. Without a name (the field left empty) they have their
numbers. A site put on another's mast by «Merge» takes that one's name, or else gives its own; «Separate» gives each its own
back, and a name given to the whole mast stays with one of them. Two masts of one name stay two sites here; in a file they
are one if they stand less than 1.5 km apart ([Columns](#columns), 3). A file's sites have the file's names.

«Azimuth» in the card is for the collected cells of a mast, on a file's site too, except those the file has an azimuth of. It
works by sectors: each has a ray from the mast and its cells. A ray is turned by its handle or by a tap on the map where the
antenna points, both to a multiple of 5°, or by a degree with «−» and «+»; «Omni» makes it a circle, for an antenna that looks everywhere (`omni` in
the CSV). «+» after the sectors adds one, a third of the circle on, then in the middle of the widest gap. The cells are listed
as in the card, a carrier a line, each with its PCI and its sector's direction; a tap puts a cell into the picked sector or
takes it out. Nothing changes before «Save». An azimuth set by hand counts as a file's: it comes before the estimate, without
«~», and has a petal of its own on the map.

A new sector comes with the cells that likely belong together: networks number a carrier's cells in a row, one a sector, in
the same order on every carrier, LTE and NR. Beside known azimuths of four networks that is right for 94 to 99 pairs of 100,
but only of carriers with three cells or more collected and no number left out between them; with two of three it is chance,
so these are left to the person. An equal PCI tells nothing: right for 35 to 55 pairs of 100 in the three large networks.
Cells collected later are offered for the sector they likely belong to.

### New sites

A site that no file has is named by its number («eNB 42609», «gNB 1357226») and its place is worked out from where the
phone was on its cells. With a fix good to 60 m every reading gives the place of the phone, the cell's RSRP and, from the
LTE timing advance or the answer to a random access (LTE and NR), the distance to the antenna: 78 m a step, 39 m on NR's
30 kHz carriers. Distances measured at several places cross at the site; one measured wrong does not pull the rest. Levels
help only a little: alone they are a kilometre off.

The site is on the map once it is within 700 m with a probability of 80 %, as an approximate one, and gets more exact with
every pass: where the circle is under 300 m, the place is typically about 70 m off. It takes a phone that moves: from
one place a distance is a ring around it, and on a straight road the
mirror point on the other side fits as well. The mark is in the middle of such places then, with a circle that holds them.
While that is too wide, the list says «no place yet». A file that has the eNB or gNB takes its cells, with the file's place.

The pencil by the coordinates in the site's card, or a tap on a cell without a place in the list, puts it where it stands:
the map moves under the pin. From then on the place stays.

Several eNBs and gNBs of one mast are placed one by one and come out up to a few hundred metres apart. «Merge» in the site's
card lists the masts of its network nearby, up to 300 m away besides what the two places may be off, and a tap makes them
one. Two approximate ones get one place, worked out from the distances to both, so a surer one; where those do not agree,
the surer of the two. One set by hand, or a file's site, keeps its place and the other goes there; on a file's site the
cells have its name and address, and «Merge into …» writes them so. «Separate» undoes it, with the places worked out anew.

What the places are worked out from, up to 60 spots a site, stays in the app's own files, is not in the shared CSV, and
goes once the place is set or the cells are forgotten; of merged ones it is kept for «Separate».

### An eNB at several places

An eNB or gNB is taken for one mast. Those of small cells and of indoor antenna systems may have their cells at several
places, miles apart. «Split» in a collected site's card is for picking the cells that stand elsewhere and putting the pin
where: they are a site of their own from then on, «eNB 1000 #2» until it is named, with its own azimuths, «Merge» and
place. The pin starts where the phone was on those cells, as far as that is known. «Undo split» takes them back, and so does
«Merge» with the site they are from.

A new cell of an eNB that was split stands nobody knows where, and an equal PCI does not tell: it is a site of its own
without a place, until that is worked out or set, and «Merge» makes it one with another. A file's sites are not split here;
in a file each place is a `site` of its own. The app's shared CSV has them so too, and once «Merge into …» has written them,
new cells of that eNB are left, as of any that a file has at several places.

1&1 in Germany (262-23) numbers up to four masts as one eNB, six cells each: there
every six is a site («eNB 218088 (7–12)»), in the files' sites too. Where distances do not agree on one place, as they
would not with such a number elsewhere, the site is not put on the map: a tap on it in «Collected» sets it where some of its
cells stand, and «Split» takes the others elsewhere.

### From saved logs

«Collect its cells» in a saved log's menu takes from the log what would have been collected while it was recorded; «From
saved logs» in «Collected» goes through all of them, the oldest first. Of a cell seen in several the latest day has the
last word. It takes about as long as opening the logs and goes on with the sheet closed. Both are there only while
«Record new data» is on; turning it off stops a pass under way. Anonymous logs have made-up cells and are left out.

The list of a log's cells and stations on the map is not this: it is made from the log each time it is opened, whether
or not anything is collected.

## The search on the map

While a file is turned on, the map has a magnifier over its buttons: the search over the sites on the map (files,
technologies and operators turned off are not looked in). Nothing typed, it lists the nearest sites. What is typed is
words, in any order, and a site has to have all of them: in its name, its address and its operator's name, or the rest of
them in one of its cells —

- a part of the site's `address` or `description` (a number there only whole), or the beginning of its operator's name;
- a part of the cell's name, its `band` (`B3`, `n78`, `GSM900`) or technology (`LTE`, `4G`);
- the beginning of its `node` or whole identity (`113931`, ECI, NCI), or both with a slash (`113931/32`);
- whole, its `code`, `channel`, `area`, GSM's CI and UMTS's C-Id.

A number after its name is looked for there alone, in the technologies that call it so: `PCI 51`, `PSC`, `BSIC`,
`eNB 113931`, `gNB`, `RNC`, `TAC 26768`, `LAC`, `EARFCN 1500`, `UARFCN`, `ARFCN`, `CI 32`, `ECI`, `NCI`. `51 1500` is the
cells with PCI 51 on channel 1500. A site tapped opens its card with the cells found marked; the card closed, the
results are back.

## CLF

Lines `MCCMNC;CID;LAC/TAC;RNC;lat;lon;0;label;0` (no header). The technology comes from the label's suffix (`_G` GSM 900,
`_D` GSM 1800, `_U` UMTS, `_L18`, `_L21`… LTE, `_N78` NR), else from the numbers (RNC given → UMTS, CID of 65536 and more
→ LTE, otherwise GSM). The site is the label up to that suffix; `AZ: 120` in the label is the azimuth.

Version 4 has more columns: `MCCMNC;CID;LAC;RNC;LAT;LON;POS-RAT;DESC;SYS;LABEL;AZI;HEIGHT;HBW;VBW;TILT;LOC`, with or
without a line of these names first. Of them are read:

- `SYS`, the technology, before the label's suffix: 1 GSM, 3 UMTS, 4 LTE, 5 NR (0 and 2: as above);
- `AZI`, the azimuth, before the label's `AZ:`: 0–359, and 360 more for an indoor sector. −1, 360 and 720 (antennas that
  look everywhere) are no direction, but 360 with `HBW` below 360 is an indoor sector to the north.

`CID` is the whole ECI or NCI there; for UMTS either the C-Id, with `RNC` if known, or both in one number.
