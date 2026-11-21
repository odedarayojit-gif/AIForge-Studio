import { useEffect, useState } from "react";
import { getDocuments } from "../services/documentService";


function Documents({
    selectedDocuments,
    setSelectedDocuments
}) {


    const [documents, setDocuments] = useState([]);


    useEffect(() => {

        async function loadDocuments(){

            try {

                const data = await getDocuments();

                setDocuments(data);

            }
            catch(error){

                console.log(
                    "Document loading error:",
                    error
                );

            }

        }


        loadDocuments();


    }, []);



    const selectDocument = (id)=>{


        if(selectedDocuments.includes(id)){


            setSelectedDocuments(
                selectedDocuments.filter(
                    docId => docId !== id
                )
            );


        }
        else{


            setSelectedDocuments([
                ...selectedDocuments,
                id
            ]);

        }

    };



    return (

        <div>

            <h2>
                My Documents 📄
            </h2>


            {
                documents.map((doc)=>(

                    <div
                    key={doc.id}
                    style={{
                        border:"1px solid #ddd",
                        padding:"10px",
                        margin:"10px"
                    }}
                    >

                    <p>
                        📄 {doc.fileName}
                    </p>


                    <button
                    onClick={()=>
                        selectDocument(doc.id)
                    }
                    >

                    {
                    selectedDocuments.includes(doc.id)
                    ?
                    "✅ Selected"
                    :
                    "Select"
                    }


                    </button>


                    </div>

                ))
            }


        </div>

    );

}


export default Documents;