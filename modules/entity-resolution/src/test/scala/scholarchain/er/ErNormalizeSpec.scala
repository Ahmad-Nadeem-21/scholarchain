package scholarchain.er

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.er.normalize.{ErNormalize, PersonName}

class ErNormalizeSpec extends AnyFunSuite:
  import ErNormalize.*

  // Default-ignorable fixtures built from code points (Phase 7 Q-c), never written as literals.
  private val Zwsp = new String(Character.toChars(0x200b)) // ZERO WIDTH SPACE (Cf)
  private val Shy = new String(Character.toChars(0x00ad)) // SOFT HYPHEN (Cf)

  test(
    "text equals the ratified hadoop-normalize-v2 results (Latin and Greek folded, final sigma)"
  ) {
    // Literals from the ratified Phase 4 decisions (repair-02, repair-03).
    assert(text("Zoë Ångström-Vœl") == "zoe angstrom voel")
    assert(text("ΠΑΠΑΔΟΠΟΥΛΟΣ") == "παπαδοπουλοσ")
    assert(text("Παπαδόπουλος") == "παπαδοπουλοσ")
    assert(text("Γιώργος") == "γιωργοσ")
    assert(text("Γ.Σ.") == text("Γ. Σ."))
    assert(text("Straße") == "strasse" && text("Łukasz Øster") == "lukasz oster")
  }

  test("text keeps Cyrillic and Devanagari marks and removes default-ignorables") {
    assert(text("Йордан") == "йордан" && text("Йордан") != text("Иордан"))
    assert(text("कोमल") != text("कमल"))
    val zeroWidth = "Ze" + Zwsp + "ro" + Shy + "Width"
    assert(
      zeroWidth.codePoints.toArray.toVector ==
        Vector(0x5a, 0x65, 0x200b, 0x72, 0x6f, 0xad, 0x57, 0x69, 0x64, 0x74, 0x68)
    )
    assert(text(zeroWidth) == "zerowidth")
  }

  test("text is idempotent") {
    Vector("Zoë Ångström-Vœl", "ΠΑΠΑΔΟΠΟΥΛΟΣ", "Йордан", "a  -- b", "Müller-Style").foreach { s =>
      assert(text(text(s)) == text(s))
    }
  }

  test("title removes markup before normalizing (divergence from v2, versioned er-normalize-v1)") {
    assert(title("On <i>k</i>-Cores in <sub>2</sub> Graphs.") == "on k cores in 2 graphs")
    assert(title("<jats:italic>Deep</jats:italic> Nets") == "deep nets")
    assert(text("On <i>k</i>-Cores") == "on i k i cores")
  }

  test("name drops the DBLP homonym suffix, reorders 'Family, Given', and drops Jr/Sr") {
    assert(name("Pell Ruskin 0002") == PersonName(Vector("pell", "ruskin")))
    assert(name("Tamarind, Bexley") == PersonName(Vector("bexley", "tamarind")))
    assert(name("John Smith, Jr.") == PersonName(Vector("john", "smith")))
    assert(name("John Smith III") == PersonName(Vector("john", "smith")))
    val n = name("B. Tamarind")
    assert(n.surname.contains("tamarind") && n.initials == Vector('b'))
    assert(n.surnameInitialKey.contains("tamarind|b"))
    assert(name("Plato").surnameInitialKey.isEmpty && name("Plato").givenNames.isEmpty)
    assert(name(null).isEmpty)
  }

  test("DOI: resolver URLs, doi: prefix, case, and percent-encoding normalize to the core form") {
    val d = Some("10.99999/scholarchain-synthetic.0002")
    Vector(
      "10.99999/SCHOLARCHAIN-SYNTHETIC.0002",
      "https://doi.org/10.99999/scholarchain-synthetic.0002",
      "http://dx.doi.org/10.99999/scholarchain-synthetic.0002",
      "doi.org/10.99999/scholarchain-synthetic.0002",
      "DOI: 10.99999/scholarchain-synthetic.0002",
      "https://doi.org/10.99999%2Fscholarchain-synthetic.0002"
    ).foreach(r => assert(doi(r) == d, r))
    assert(doi("11.1/x").isEmpty && doi("").isEmpty && doi(null).isEmpty)
  }

  test("arXiv: prefixes, abs and pdf URLs, and version suffixes") {
    Vector(
      "9999.00001",
      "arXiv:9999.00001v3",
      "https://arxiv.org/abs/9999.00001v2",
      "https://arxiv.org/pdf/9999.00001.pdf"
    ).foreach(r => assert(arxiv(r).contains("9999.00001"), r))
    assert(arxiv("hep-th/9901001v1").contains("hep-th/9901001"))
    assert(arxiv("not an id").isEmpty)
  }

  test("ORCID: bare, URL, scheme-less orcid.org, and orcid: forms; check character enforced") {
    Vector(
      "0000-0000-0000-001X",
      "0000-0000-0000-001x",
      "https://orcid.org/0000-0000-0000-001X",
      "orcid.org/0000-0000-0000-001X",
      "orcid:0000-0000-0000-001X"
    )
      .foreach(r => assert(orcid(r).contains("0000-0000-0000-001X"), r))
    assert(orcid("0000-0000-0000-0010").isEmpty)
  }

  test("OpenAlex, Semantic Scholar, DBLP key and person, repository URL") {
    assert(openAlexWork("https://openalex.org/w0000000001").contains("W0000000001"))
    assert(openAlexAuthor("A0000000001").contains("A0000000001"))
    assert(openAlexAuthor("W1").isEmpty)
    assert(semanticScholar("900000101").contains("900000101"))
    assert(
      semanticScholar("https://www.semanticscholar.org/paper/Some-Title/abc123").contains("abc123")
    )
    assert(semanticScholar("a b").isEmpty)
    assert(dblpKey("journals/scsynth/QuorvaneTA19").contains("journals/scsynth/QuorvaneTA19"))
    assert(dblpPerson("  Pell   Ruskin 0002 ").contains("Pell Ruskin 0002"))
    assert(repositoryUrl(
      "https://www.GitHub.com/Owner/Repo.git?tab=x#y"
    ).contains("github.com/owner/repo"))
    assert(repositoryUrl("git@gitlab.com:grp/proj.git").contains("gitlab.com/grp/proj"))
    assert(repositoryUrl("https://example.org/a/b").isEmpty)
  }

  test("classifyLink sorts ee links into DOI, arXiv, repository, other") {
    assert(classifyLink("https://doi.org/10.99999/x") == LinkKind.Doi("10.99999/x"))
    assert(classifyLink("https://arxiv.org/abs/9999.00001") == LinkKind.Arxiv("9999.00001"))
    assert(classifyLink("https://github.com/a/b") == LinkKind.Repository("github.com/a/b"))
    assert(classifyLink("https://example.org/") == LinkKind.Other)
  }
